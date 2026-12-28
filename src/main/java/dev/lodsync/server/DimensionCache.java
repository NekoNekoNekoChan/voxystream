package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.SectionCodec.Blob;
import dev.lodsync.core.SectionKey;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.*;
import java.util.concurrent.*;

final class DimensionCache {
    // Single server writer. Subscription rechecks hashes before sending even an interim plan.
    final Map<SectionKey,LodStore.Meta> published=new ConcurrentHashMap<>();
    final Set<SectionKey> roots=ConcurrentHashMap.newKeySet();
    final Set<Long> loaded=ConcurrentHashMap.newKeySet();
    long revision;
    private final Map<SectionKey,Blob> memory=new HashMap<>();
    // Writer-only canonical bodies for the bounded memory backend, independent of network projection.
    private final Map<SectionKey,Blob> sources=new HashMap<>();
    private final ArrayDeque<SectionKey> outdated=new ArrayDeque<>();
    private volatile int projection=FarView.signature(SyncConfig.get());
    private volatile boolean refreshing;
    private final LinkedHashMap<ChunkPos,LinkedHashSet<ChunkPos>> groups=new LinkedHashMap<>();
    private final Map<Long,Long> dirtySince=new HashMap<>();
    private final long[] latency=new long[1024];
    private int pending,samples;
    private volatile int l0,errors;
    private final int[] counts=new int[5];
    private volatile Pyramid pyramid=new Pyramid();
    private CompletableFuture<Pyramid.Result> running;
    private List<Long> deferred=List.of();
    private LodStore store;
    LodStore.Table table;
    private Anvil.Context context;
    private boolean overworld;
    private volatile long liveColumns;
    private long batchStart;
    final Executor analysis;

    DimensionCache() { this(Runnable::run); }
    DimensionCache(Executor analysis) { this.analysis=analysis; }

    void attach(LodStore store,String id,Anvil.Context context) {
        this.context=context;
        overworld="minecraft:overworld".equals(id);
        if (store==null) pyramid=new Pyramid(null,SyncConfig.get().hotGridLimit,overworld,SyncConfig.get(),analysis);
        this.store=store;
        if (store!=null) {
            table=store.tables.get(id);
            pyramid=new Pyramid(table,SyncConfig.get().hotGridLimit,overworld,SyncConfig.get(),analysis);
            drain();
        }
    }
    private void publish(SectionKey k,LodStore.Meta m) {
        revision++;
        if (published.put(k,m)==null) counts[k.level()]++;
        if (k.level()==4) roots.add(k);
    }
    void publishMemory(SectionKey key,Blob blob) {
        memory.put(key,blob);
        publish(key,new LodStore.Meta(blob.hash(),blob.visible(),blob.empty(),true,0,blob.wire().length));
    }
    void drain() { if (table!=null) table.drain(this::publish); }
    Blob request(SectionKey key,LodStore.Meta m) {
        return table==null?memory.get(key):table.request(key,m);
    }
    void capture(boolean enabled) {
        groups.clear();
        dirtySince.clear();
        pending=0;
        if (enabled) for (long key:loaded) mark(ChunkPos.unpack(key));
    }
    void mark(ChunkPos pos) {
        if (!SyncConfig.get().liveCaptureEnabled) return;
        var group=new ChunkPos(pos.x()>>2,pos.z()>>2);
        if (groups.computeIfAbsent(group,k->new LinkedHashSet<>()).add(pos)) {
            pending++;
            dirtySince.put(pos.pack(),System.nanoTime());
        }
        if (pending>8192) pollColumn();
    }
    ChunkPos pollColumn() {
        if (pending==0) return null;
        var first=groups.firstEntry().getValue();
        var pos=first.removeFirst();
        pending--;
        var start=dirtySince.remove(pos.pack());
        if (start!=null) batchStart=Math.min(batchStart,start);
        if (first.isEmpty()) groups.pollFirstEntry();
        return pos;
    }
    int backlog() { return pending+(running==null?0:1); }
    private static DataLayer light(ServerLevel level, LightLayer layer, SectionPos pos) {
        var data=level.getLightEngine().getLayerListener(layer).getDataLayerData(pos);
        return data==null?null:data.copy();
    }

    // Writer only. A column source fence and its four mip levels share one commit.
    int apply(Map<Long,List<Pyramid.Snapshot>> columns,boolean live) {
        return apply(columns,live,k->{});
    }
    int apply(Map<Long,List<Pyramid.Snapshot>> columns,boolean live,java.util.function.LongConsumer retry) {
        var snapshots=new ArrayList<Pyramid.Snapshot>();
        var tops=new HashMap<Long,Integer>();
        for (var entry:columns.entrySet()) {
            long key=entry.getKey();
            if (!live && table.live(key)) continue;
            if (!live && loaded.contains(key)) {
                retry.accept(key);
                continue;
            }
            var column=entry.getValue();
            if (column.isEmpty()) continue;
            snapshots.addAll(column);
            int top=column.getLast().pos().y();
            // Explicitly clear former high terrain, independently of neighboring columns.
            int last=table.previousTop(key);
            for (int y=top+1;y<=last;y++) {
                snapshots.add(new Pyramid.Snapshot(SectionPos.of(ChunkPos.unpack(key),y),
                        new LevelChunkSection(context.factory()),null,context.hasSky()?new DataLayer(15):null));
            }
            tops.put(key,top);
        }
        if (!snapshots.isEmpty()) {
            try {
                var result=pyramid.apply(snapshots);
                l0=result.l0();
                table.stage(result.changed(),tops,live,analysis);
                if (live) liveColumns+=tops.size();
            } catch (RuntimeException e) {
                // A failed paste must not leak through a later sibling update.
                pyramid=new Pyramid(table,SyncConfig.get().hotGridLimit,overworld,SyncConfig.get(),analysis);
                throw e;
            }
        }
        return columns.size()-tops.size();
    }

    void tick(ServerLevel level,Executor executor,boolean subscribed) {
        drain();
        if (running!=null) {
            if (!running.isDone()) return;
            try {
                var result=running.join();
                if (result!=null) {
                    for (var key:result.removed()) {
                        revision++;
                        if (published.remove(key)!=null) counts[key.level()]--;
                        memory.remove(key);
                        roots.remove(key);
                    }
                    result.changed().forEach(this::publishMemory);
                    l0=result.l0();
                    errors+=result.errors();
                }
                // The disk guard may have closed after the server detached the columns.
                for (long key:deferred) if (loaded.contains(key)) mark(ChunkPos.unpack(key));
                deferred=List.of();
                latency[samples++ & 1023]=(System.nanoTime()-batchStart)/1_000_000;
            } catch (CompletionException e) {
                errors++;
                SyncMod.LOG.warn("LOD snapshot failed dimension={}",level.dimension().identifier(),e);
            }
            running=null;
        }
        var cfg=SyncConfig.get();
        boolean refresh=table==null && (refreshing || projection!=FarView.signature(cfg));
        if ((!refresh && pending==0) || (table==null?!subscribed:!store.writable())) return;
        var columns=new LinkedHashMap<Long,List<Pyramid.Snapshot>>();
        batchStart=System.nanoTime();
        for (int i=0;i<cfg.chunkSamplesPerTick && pending>0;i++) {
            var pos=pollColumn();
            var chunk=level.getChunkSource().getChunkNow(pos.x(),pos.z());
            if (chunk==null) continue;
            int min=chunk.getMinSectionY();
            var sections=chunk.getSections();
            boolean sky=level.dimensionType().hasSkyLight();
            var column=Anvil.snapshots(pos,min,sections,sky,
                    (layer,j)->light(level,layer,SectionPos.of(pos,min+j)),true);
            if (table==null) {
                // The optional in-memory backend has no column_source table.
                for (int j=column.size();j<sections.length;j++) {
                    int y=min+j;
                    if (y< -256 || y>255 || !published.containsKey(SectionKey.at(1,pos.x()*16,y*16,pos.z()*16))) continue;
                    var p=SectionPos.of(pos,y);
                    var layer=sky?light(level,LightLayer.SKY,p):null;
                    column.add(new Pyramid.Snapshot(p,sections[j].copy(),light(level,LightLayer.BLOCK,p),
                            layer==null && sky?new DataLayer(15):layer));
                }
            }
            columns.put(pos.pack(),column);
        }
        if (!columns.isEmpty() || refresh) running=CompletableFuture.supplyAsync(()->{
            if (table==null) {
                var result=pyramid.apply(columns.values().stream().flatMap(List::stream).toList());
                result.removed().forEach(sources::remove);
                sources.putAll(result.changed());
                if (projection!=FarView.signature(cfg)) {
                    projection=FarView.signature(cfg);
                    outdated.clear();
                    outdated.addAll(sources.keySet());
                }
                for (int i=0;i<16 && !outdated.isEmpty();i++) {
                    var key=outdated.removeFirst();
                    if (sources.containsKey(key)) result.changed().put(key,sources.get(key));
                }
                refreshing=!outdated.isEmpty();
                var keys=List.copyOf(result.changed().keySet());
                var views=Background.map(analysis,keys,key->{
                    try { return FarView.project(result.changed().get(key),FarView.profile(key.level(),cfg)); }
                    catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                });
                for (int i=0;i<keys.size();i++) result.changed().put(keys.get(i),views.get(i));
                return result;
            }
            if (store.writable()) {
                apply(columns,true);
                store.maybeFlush();
            } else {
                // Visible to the tick only after running.join().
                deferred=List.copyOf(columns.keySet());
            }
            return null;
        },executor);
    }
    String status() {
        drain();
        counts[0]=l0;
        var sorted=Arrays.copyOf(latency,Math.min(samples,latency.length));
        Arrays.sort(sorted);
        return "L0..4="+Arrays.toString(counts)+" pending="+pending+" busy="+(running!=null)+" errors="+errors+
                " hotGrid="+pyramid.gridCount+" liveCols="+liveColumns+" coldReads="+(table==null?0:table.reads.get())+
                " dirtyToMipP95ms="+(sorted.length==0?0:sorted[(sorted.length-1)*95/100]);
    }
}
