package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import net.minecraft.world.level.ChunkPos;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Single low-priority producer. At most one outstanding job on the mip writer.
 * The producer continues when the dedicated server suspends empty-world ticks. */
final class Prewarm implements AutoCloseable {
    enum State { IDLE, RUNNING, YIELDING_LOAD, PAUSED, DISK_GUARD, DONE }
    record Player(String name,int x,int z,int dx,int dz) {
        Player(String name,int x,int z) { this(name,x,z,0,0); }
        Player movedFrom(Player before) {
            return before==null ? this : new Player(name,x,z,x-before.x,z-before.z);
        }
        long heading(Region region) {
            return (region.x*512L+256-x)*dx+(region.z*512L+256-z)*dz;
        }
        String center() { return name+"@"+(x>>9)+","+(z>>9); }
    }
    record Scope(int x,int z,int blocks,boolean center,Selection.Shape shape) {
        // Legacy constructor takes chunks. Both paths measure offsets from the center chunk.
        Scope(int x,int z,int chunks,boolean center) {
            this(x,z,chunks<0?-1:chunks*16,center,Selection.Shape.square);
        }
        static Scope configured(SyncConfig c) {
            return new Scope(c.prewarmCenterX,c.prewarmCenterZ,-1,"center".equals(c.prewarmOrder));
        }
        boolean contains(int cx,int cz) {
            if (blocks<0) return true;
            long dx=Math.abs((long)cx-(x>>4))*16,dz=Math.abs((long)cz-(z>>4))*16;
            return Math.max(dx,dz)<=blocks && (shape==Selection.Shape.square || dx*dx+dz*dz<=(long)blocks*blocks);
        }
        boolean intersects(int rx,int rz) {
            int left=rx*32,top=rz*32;
            return contains(Math.clamp(x>>4,left,left+31),Math.clamp(z>>4,top,top+31));
        }
        String describe() {
            String chunks=blocks%16==0?Integer.toString(blocks/16):Double.toString(blocks/16.0);
            return "center=("+x+", "+z+") "+(blocks<0?"shape=square radius=unbounded order="+(center?"center":"recent"):
                    "radius="+blocks+" blocks ("+chunks+" chunks) shape="+shape);
        }
    }
    static final class Control {
        volatile State state=State.IDLE;
        volatile boolean paused,cancelled;
        void pause() { if (!cancelled && state!=State.DONE) { paused=true; state=State.PAUSED; } }
        void resume() { if (!cancelled && paused) { paused=false; state=State.RUNNING; } }
        void cancel() { cancelled=true; state=State.IDLE; }
        State gate(SyncConfig c,double mspt,int pending,int players,boolean disk) {
            if (cancelled) return State.IDLE;
            if (paused) return State.PAUSED;
            if (!disk) return State.DISK_GUARD;
            if (!Double.isFinite(mspt) || mspt>c.prewarmMaxMspt || pending>c.prewarmMaxLivePending ||
                    (players>0 && !c.prewarmWhenPlayersOnline)) return State.YIELDING_LOAD;
            return State.RUNNING;
        }
    }
    record Region(int x,int z,long time,long size,long distance) {
        long key() { return ChunkPos.pack(x,z); }
        byte[] checkpoint(BitSet mask) {
            return ByteBuffer.allocate(144).putLong(time).putLong(size).put(mask.toByteArray()).array();
        }
        BitSet resume(byte[] bytes) {
            if (bytes==null || bytes.length!=144) return new BitSet();
            var b=ByteBuffer.wrap(bytes);
            return b.getLong()==time && b.getLong()==size?BitSet.valueOf(b.slice()):new BitSet();
        }
    }
    private record Parsed(int slot,long key,Anvil.Status status,boolean structure,List<Pyramid.Snapshot> column,Exception failure) {}
    private static Parsed parse(Anvil file,Anvil.Context context,int slot,int x,int z) {
        long key=ChunkPos.pack(x,z);
        try {
            var tag=file.read(x,z);
            var status=Anvil.status(tag);
            return new Parsed(slot,key,status,"minecraft:structure_starts".equals(tag.getStringOr("Status","")),
                    status==Anvil.Status.FULL ? context.parse(tag) : List.of(),null);
        } catch (RuntimeException | IOException bad) {
            return new Parsed(slot,key,null,false,List.of(),bad);
        }
    }
    private static final class RegionChanged extends IOException {}
    private static final int MAX_REGION_RETRIES=8;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),Thread.ofPlatform().daemon().priority(Thread.MIN_PRIORITY)
                    .name("LOD prewarm").factory(),new ThreadPoolExecutor.DiscardOldestPolicy());
    private final ExecutorService writer;
    record Target(Path dir,Anvil.Context context,DimensionCache cache) {}
    private final Map<String,Target> dimensions;
    private final LodStore store;
    private final Supplier<SyncConfig> settings;
    private volatile Run current;
    // Scheduling decisions are confined to the tick thread. No world/player reference escapes it.
    private boolean manual,disabled,paused,resumeAuto;
    private long lastRead; // producer only, shared across retargets
    volatile double mspt;
    volatile int players,pending;
    private volatile int interval=15;
    private volatile boolean silent;
    private volatile long lastLog=System.nanoTime();

    Prewarm(Path dir,Anvil.Context context,DimensionCache cache,LodStore store,ExecutorService writer,SyncConfig config) {
        this(Map.of(config.prewarmDimension,new Target(dir,context,cache)),store,writer,config);
    }
    Prewarm(Map<String,Target> dimensions,LodStore store,ExecutorService writer,SyncConfig config) {
        this.dimensions=Map.copyOf(dimensions);
        this.store=store;
        this.writer=writer;
        settings=config.source();
    }
    // The legacy entry point retains the configured region budget, including explicit radii.
    void start(Scope scope) {
        var c=settings.get();
        start(c.prewarmDimension,scope,c.prewarmMaxRegions);
    }
    CompletableFuture<Integer> start(String dimension,Scope scope) {
        return start(dimension,scope,Integer.MAX_VALUE);
    }
    private CompletableFuture<Integer> start(String dimension,Scope scope,int limit) {
        if (!dimensions.containsKey(dimension)) throw new IllegalArgumentException("Dimension unavailable: "+dimension);
        resumeAuto=resumeAuto || (!manual && current!=null && current.targets.isEmpty() && current.finish==0
                && !current.control.cancelled && settings.get().autoPrewarmEnabled);
        manual=true;
        disabled=paused=false;
        return replace(dimension,scope,List.of(),limit).count;
    }
    void automatic() {
        var c=settings.get();
        if (!dimensions.containsKey(c.prewarmDimension)) return;
        manual=false;
        replace(c.prewarmDimension,Scope.configured(c),List.of(),c.prewarmMaxRegions);
    }
    private Run replace(String dimension,Scope scope,List<Player> targets,int limit) {
        if (current!=null) current.cancel();
        Run run=new Run(dimension,scope,List.copyOf(targets),limit);
        current=run;
        worker.execute(()->{ if (!run.control.cancelled) run.run(); });
        return run;
    }
    void reconfigure(SyncConfig before) {
        var c=settings.get();
        boolean autoChanged=before.autoPrewarmEnabled!=c.autoPrewarmEnabled ||
                !before.prewarmDimension.equals(c.prewarmDimension) || before.prewarmMaxRegions!=c.prewarmMaxRegions ||
                !Scope.configured(before).equals(Scope.configured(c));
        boolean followChanged=before.playerFollowPrewarmEnabled!=c.playerFollowPrewarmEnabled ||
                before.prewarmWhenPlayersOnline!=c.prewarmWhenPlayersOnline ||
                before.playerFollowRegionRadius!=c.playerFollowRegionRadius ||
                before.playerFollowMaxRegionsPerPlayer!=c.playerFollowMaxRegionsPerPlayer;
        if (manual && current!=null && current.finish==0 && current.control.state!=State.DONE) {
            if (autoChanged) resumeAuto=c.autoPrewarmEnabled;
            return;
        }
        if (autoChanged || followChanged && current!=null && !current.targets.isEmpty()) {
            if (!before.autoPrewarmEnabled && c.autoPrewarmEnabled) disabled=false;
            if (current!=null) current.cancel();
            current=null;
            manual=false;
            resumeAuto=c.autoPrewarmEnabled;
            resumeAutomatic();
        }
    }
    private void resumeAutomatic() {
        if (!disabled && !paused && resumeAuto) {
            resumeAuto=false;
            automatic();
        }
    }
    void follow(List<Player> targets) {
        var config=settings.get();
        if (disabled || paused || !dimensions.containsKey(config.prewarmDimension)) return;
        Run r=current;
        if (manual && r!=null && r.finish==0) return;
        if (manual) {
            manual=false;
            resumeAutomatic();
            r=current;
        }
        if (!config.playerFollowPrewarmEnabled || !config.prewarmWhenPlayersOnline) return;
        if (targets.isEmpty()) {
            if (r!=null && !r.targets.isEmpty()) {
                r.cancel();
                current=null;
                resumeAutomatic();
            }
            return;
        }
        if (r!=null && r.targets.isEmpty() && r.finish==0 && !r.control.cancelled) resumeAuto=true;
        if (r!=null && !r.control.cancelled && r.targets.size()==targets.size()) {
            boolean same=true;
            for (int i=0;i<targets.size();i++) {
                Player old=r.targets.get(i),p=targets.get(i);
                if (!p.name.equals(old.name) || p.x>>9!=old.x>>9 || p.z>>9!=old.z>>9) { same=false; break; }
            }
            if (same && (r.finish==0 || System.nanoTime()-r.finish<TimeUnit.MINUTES.toNanos(1))) return;
        }
        var previous=new HashMap<String,Player>();
        if (r!=null) for (var p:r.targets) previous.put(p.name,p);
        replace(config.prewarmDimension,new Scope(0,0,-1,true),targets.stream().map(p->p.movedFrom(previous.get(p.name))).toList(),config.prewarmMaxRegions);
    }
    String command(String cmd) {
        Run r=current;
        switch (cmd) {
            case "pause" -> { paused=true; if (r!=null) r.control.pause(); }
            case "resume" -> { disabled=paused=false; if (r!=null) r.control.resume(); else resumeAutomatic(); }
            case "cancel" -> {
                disabled=true;
                manual=resumeAuto=false;
                if (r!=null) r.cancel();
            }
        }
        return status();
    }
    String status() {
        var config=settings.get();
        Run r=current;
        return (r==null?"prewarm=IDLE follow=false":r.status())+" followEnabled="+
                (config.playerFollowPrewarmEnabled && config.prewarmWhenPlayersOnline && !disabled)+
                " paused="+paused+" livePending="+pending;
    }
    String quiet(int seconds) {
        interval=seconds;
        lastLog=System.nanoTime();
        return "Progress log interval="+seconds+"s silent="+silent;
    }
    String toggleSilent() {
        silent=!silent;
        return "silent="+silent+" interval="+interval+"s";
    }
    boolean due(long now) {
        return !silent && interval>0 && now-lastLog>=TimeUnit.SECONDS.toNanos(interval);
    }
    void report() {
        long now=System.nanoTime();
        Run r=current;
        if (r!=null && r.finish==0 && !r.control.cancelled && due(now)) {
            lastLog=now;
            SyncMod.LOG.info("LOD {}",progress());
        }
    }
    String progress() {
        Run r=current;
        return (r==null?"IDLE dimension="+settings.get().prewarmDimension:r.progress())+
                String.format(Locale.ROOT," | store %.1f MiB, free %.1f GiB | %.2f MSPT",store.bytes/1048576.,store.free/1073741824.,mspt);
    }
    public void close() {
        command("cancel");
        worker.shutdown();
        SyncMod.await(worker);
    }

    private final class Run {
        final String dimension;
        final Path dir;
        final DimensionCache cache;
        final Anvil.Context context;
        final CompletableFuture<Integer> count=new CompletableFuture<>();
        final int limit;
        volatile int slots;
        final long[] recent=new long[1280]; // last five seconds at the maximum permitted rate
        final Scope scope;
        final Control control=new Control();
        final long start=System.nanoTime();
        volatile long finish;
        long nextYieldLog;
        volatile long waitingNanos;
        volatile int regions,unchanged,changedFiles,selected,scanned,full,notFull,structureStarts,old,future,errors,live,yields;
        volatile String region="-";
        final List<Player> targets;
        final String centers;
        Run(String dimension,Scope scope,List<Player> targets,int limit) {
            this.dimension=dimension;
            Target target=dimensions.get(dimension);
            dir=target.dir;
            cache=target.cache;
            context=target.context;
            this.limit=limit;
            this.scope=scope;
            this.targets=targets;
            centers=targets.stream().map(Player::center).toList().toString();
            control.state=State.RUNNING;
        }
        void cancel() {
            control.cancel();
            count.cancel(false);
        }
        int rate() {
            var c=settings.get();
            return players>0?c.prewarmOnlineChunksPerSec:c.prewarmIdleChunksPerSec;
        }
        synchronized void recordRead() {
            recent[scanned%recent.length]=System.nanoTime();
            scanned++;
        }
        synchronized double cps(long now) {
            int n=0;
            while (n<Math.min(scanned,recent.length) && now-recent[(scanned-1-n)%recent.length]<5_000_000_000L) n++;
            return n/Math.clamp((now-start)/1e9,1,5);
        }
        String progress() {
            long now=System.nanoTime();
            State state=control.state;
            double fraction=state==State.DONE?1:selected==0?0:Math.min(1,(regions+slots/1024.)/selected);
            String eta="--";
            if (state==State.DONE) eta="0s";
            else if (state==State.RUNNING && fraction>0) {
                long seconds=(long)Math.ceil(Math.max(0,now-start-waitingNanos)/1e9*(1-fraction)/fraction);
                eta=String.format(Locale.ROOT,"%dh %02dm %02ds",seconds/3600,seconds/60%60,seconds%60);
            }
            String area=targets.isEmpty()?scope.describe():"follow="+centers+" shape=square radius="+settings.get().playerFollowRegionRadius+"r";
            return String.format(Locale.ROOT,"%s dimension=%s %s | %.2f%% regions %d/%s | columns %d, skipped %d, unchanged regions %d, errors %d | %.1f cps ETA %s",
                    state,dimension,area,100*fraction,regions,count.isDone()?Integer.toString(selected):"?",
                    scanned,live+old+notFull+future,unchanged,errors,cps(now),eta);
        }
        String status() {
            double sec=((finish==0?System.nanoTime():finish)-start)/1e9;
            return "prewarm="+control.state+" follow="+(!targets.isEmpty() && !control.cancelled)+
                    " targets="+centers+" region="+region+" regions="+regions+"/"+selected+
                    " unchanged="+unchanged+" scanned="+scanned+" full="+full+" skippedNotFull="+notFull+
                    " structureStarts="+structureStarts+" skippedOldVersion="+old+" future="+future+" skippedLive="+live+" bad="+errors+
                    " changedFiles="+changedFiles+" yields="+yields+" cap="+rate()+" cps="+Math.round(scanned/Math.max(sec,.001)*10)/10.0;
        }
        boolean ready() throws InterruptedException {
            while (!control.cancelled) {
                State s=control.gate(settings.get(),mspt,pending,players,store.writable() && store.space(1L<<20));
                if (s==State.YIELDING_LOAD && control.state!=s) {
                    yields++;
                    long now=System.nanoTime();
                    if (!targets.isEmpty() && (yields==1 || now-nextYieldLog>=0)) {
                        nextYieldLog=now+TimeUnit.SECONDS.toNanos(30);
                        SyncMod.LOG.info("LOD prewarm YIELDING_LOAD targets={} pending={} mspt={} yields={}",centers,pending,mspt,yields);
                    }
                }
                control.state=s;
                if (s==State.RUNNING) return true;
                if (s==State.DISK_GUARD) store.warn("prewarm DISK_GUARD",null);
                long before=System.nanoTime();
                Thread.sleep(100);
                waitingNanos+=System.nanoTime()-before;
            }
            return false;
        }
        void error(String what,Exception e) {
            errors++;
            store.warn("skipping "+what,e);
        }
        // Direct bounded path probes only. DONE files do not consume a player's budget.
        List<Region> nearby() throws Exception {
            var config=settings.get();
            int radius=config.playerFollowRegionRadius;
            var queues=new ArrayList<ArrayDeque<Region>>();
            var seen=new HashMap<Long,Boolean>();
            for (var p:targets) {
                var choices=new ArrayList<Region>();
                for (int dx=-radius;dx<=radius;dx++) for (int dz=-radius;dz<=radius;dz++) {
                    if (!ready()) return List.of();
                    int x=(p.x>>9)+dx,z=(p.z>>9)+dz;
                    Path path=dir.resolve("r."+x+"."+z+".mca");
                    try {
                        var a=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                        if (!a.isRegularFile()) continue;
                        long rx=x*512L+256-p.x,rz=z*512L+256-p.z;
                        var r=new Region(x,z,a.lastModifiedTime().toMillis(),a.size(),rx*rx+rz*rz);
                        if (!seen.containsKey(r.key())) {
                            boolean done=r.resume(writer.submit(()->cache.table.checkpoint(r.key())).get()).cardinality()==1024;
                            seen.put(r.key(),done);
                            if (done) unchanged++;
                        }
                        if (!seen.get(r.key())) choices.add(r);
                    } catch (NoSuchFileException missing) { /* Sparse world, never generate. */ }
                    catch (IOException e) { error(path.toString(),e); }
                }
                choices.sort(Comparator.comparingLong(Region::distance)
                        .thenComparing(Comparator.comparingLong(p::heading).reversed())
                        .thenComparingInt(Region::x).thenComparingInt(Region::z));
                queues.add(new ArrayDeque<>(choices));
            }
            var result=new LinkedHashMap<Long,Region>();
            for (int round=0;round<config.playerFollowMaxRegionsPerPlayer;round++) {
                for (var q:queues) {
                    while (!q.isEmpty()) {
                        var r=q.removeFirst();
                        if (result.putIfAbsent(r.key(),r)==null) break;
                    }
                    if (result.size()>=limit) return List.copyOf(result.values());
                }
            }
            return List.copyOf(result.values());
        }

        boolean permit() throws InterruptedException {
            while (ready()) {
                int cap=rate();
                long now=System.nanoTime();
                long delay=(1_000_000_000L+cap-1)/cap-(now-lastRead);
                if (lastRead==0 || delay<=0) {
                    lastRead=now;
                    return true;
                }
                TimeUnit.NANOSECONDS.sleep(Math.min(delay,50_000_000L));
            }
            return false;
        }
        void scan(Region r) throws Exception {
            region=r.x+","+r.z;
            BitSet committedMask=r.resume(writer.submit(()->cache.table.checkpoint(r.key())).get());
            if (committedMask.cardinality()==1024) { unchanged++; return; }
            var path=dir.resolve("r."+r.x+"."+r.z+".mca");
            Region cur=r;
            for (int retries=0;;retries++) {
                try {
                    scan(cur,path,committedMask);
                    return;
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof RegionChanged || e.getCause() instanceof NoSuchFileException)) throw e;
                    changedFiles++;
                } catch (NoSuchFileException missing) {
                    return;
                }
                if (retries==MAX_REGION_RETRIES || !ready()) return;
                Thread.sleep(100);
                if (!ready()) return;
                try {
                    var attr=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    if (!attr.isRegularFile()) return;
                    cur=new Region(cur.x,cur.z,attr.lastModifiedTime().toMillis(),attr.size(),cur.distance);
                } catch (NoSuchFileException missing) {
                    return;
                }
            }
        }
        void scan(Region cur,Path path,BitSet committedMask) throws Exception {
            try (var file=new Anvil(dir,cur.x,cur.z)) {
                int i=0;
                while (i<1024 && ready()) {
                    int batch=Math.min(16,Math.max(1,rate()/4));
                    var columns=new LinkedHashMap<Long,List<Pyramid.Snapshot>>();
                    var batchSlots=new BitSet(1024);
                    var reads=new ArrayList<CompletableFuture<Parsed>>(batch);
                    try {
                        while (i<1024 && reads.size()<batch && !control.cancelled && !control.paused) {
                            if ((i&15)==0 && !ready()) return;
                            // Traverse each 4x4 L1 footprint together.
                            int slot=((i>>4&7)*4+(i&3))+32*((i>>7)*4+(i>>2&3));
                            i++;
                            int cx=cur.x*32+(slot&31),cz=cur.z*32+(slot>>5);
                            if (committedMask.get(slot) || !scope.contains(cx,cz)) continue;
                            if (!file.present(slot)) { batchSlots.set(slot); continue; }
                            long key=ChunkPos.pack(cx,cz);
                            if (cache.loaded.contains(key)) { live++; continue; }
                            if (writer.submit(()->cache.table.live(key)).get()) {
                                live++;
                                batchSlots.set(slot);
                                continue;
                            }
                            if (!permit()) return;
                            recordRead();
                            var ctx=context;
                            reads.add(CompletableFuture.supplyAsync(()->parse(file,ctx,slot,cx,cz),cache.analysis));
                        }
                    } finally {
                        // Shared positional reads must finish before closing/reopening this channel,
                        // including on pause, cancellation and failed writer lookups.
                        CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).join();
                    }
                    for (var read:reads) {
                        var parsed=read.resultNow();
                        if (parsed.failure!=null) {
                            error(ChunkPos.unpack(parsed.key).toString(),parsed.failure);
                            continue;
                        }
                        switch (parsed.status) {
                            case NOT_FULL -> { notFull++; if (parsed.structure) structureStarts++; }
                            case OLD_VERSION -> old++;
                            case FUTURE_VERSION -> future++;
                            case FULL -> columns.put(parsed.key,parsed.column);
                        }
                        batchSlots.set(parsed.slot);
                    }
                    if (!ready()) return;
                    // Revalidate after a possible pressure pause, on every writer retry.
                    while (!writer.submit(()->{
                        if (control.gate(settings.get(),mspt,pending,players,store.writable() && store.space(1L<<20))!=State.RUNNING) return false;
                        var attr=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                        if (!attr.isRegularFile() || attr.size()!=cur.size || attr.lastModifiedTime().toMillis()!=cur.time)
                            throw new RegionChanged();
                        int removed=cache.apply(columns,false,key->{
                            var pos=ChunkPos.unpack(key);
                            batchSlots.clear((pos.x()&31)+32*(pos.z()&31));
                        });
                        live+=removed;
                        full+=columns.size()-removed;
                        var checkpointMask=(BitSet)committedMask.clone();
                        checkpointMask.or(batchSlots);
                        cache.table.checkpoint(cur.key(),cur.checkpoint(checkpointMask));
                        store.maybeFlush();
                        return true;
                    }).get()) if (!ready()) return;
                    committedMask.or(batchSlots);
                    slots=i;
                }
            }
        }
        void run() {
            try {
                if (limit!=Integer.MAX_VALUE && !ready()) return;
                var list=targets.isEmpty()?Selection.regions(dir,scope,limit,()->control.cancelled):nearby();
                if (control.cancelled) return;
                selected=list.size();
                count.complete(selected);
                SyncMod.LOG.info("LOD prewarm {} targets={} selected={} unchanged={} first={}",dir,centers,selected,unchanged,list.stream().limit(12).toList());
                for (var r:list) {
                    if (!ready()) return;
                    try { scan(r); }
                    catch (ExecutionException | IOException | RuntimeException e) { error(region,e); }
                    if (control.cancelled) return;
                    slots=0;
                    regions++;
                }
                if (!ready()) return;
                writer.submit(store::flush).get();
                if (ready()) control.state=State.DONE;
            } catch (Exception e) {
                count.completeExceptionally(e);
                error(region,e);
                control.state=State.IDLE;
            } finally {
                if (control.cancelled) {
                    control.state=State.IDLE;
                    // Replacements reuse the writer's staged checkpoints. Avoid queuing a
                    // synchronous disk commit on every player crossing.
                    if (current==this) writer.execute(store::flush);
                }
                finish=System.nanoTime();
                SyncMod.LOG.info("LOD {}",status());
            }
        }
    }
}
