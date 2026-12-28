package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.SectionCodec;
import dev.lodsync.core.SectionCodec.Blob;
import dev.lodsync.core.SectionKey;
import org.h2.mvstore.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** One database per save. Only LOD mip mutates tables after bootstrap.
 * Staging stays outside H2, so readers can never see a partially written batch. */
final class LodStore implements AutoCloseable {
    record Dimension(String id,int minY,int height) {}
    record Meta(UUID hash,int visible,int empty,boolean live,long epoch,int wireSize) {
        byte[] pack() {
            return ByteBuffer.allocate(31).putLong(hash.getMostSignificantBits()).putLong(hash.getLeastSignificantBits())
                    .put((byte)visible).put((byte)empty).put((byte)(live?1:0)).putLong(epoch).putInt(wireSize).array();
        }
        static Meta unpack(byte[] b) {
            var in=ByteBuffer.wrap(b);
            var m=new Meta(new UUID(in.getLong(),in.getLong()),in.get()&255,in.get()&255,in.get()!=0,in.getLong(),in.getInt());
            if (b.length!=31 || m.wireSize<10 || m.wireSize>SectionCodec.MAX_WIRE || (m.visible&m.empty)!=0)
                throw new IllegalArgumentException("invalid LOD index");
            return m;
        }
    }
    // Version the irreversible sampling choices separately from reversible network projection.
    static String sampling(SyncConfig c) {
        String mode=c.surfaceMode?(c.pureShell()?"pureshell":"surface")+c.surfaceDepth:"full";
        return mode+(c.normalizeVisualPalette?"-visual":"-exact");
    }
    static String fileName(SyncConfig c) { return "lod_v2-"+sampling(c)+".mv"; }

    // Hold one canonical sampled body, plus the projected identity for I/O-free planning.
    private record Index(Meta source,int profile,UUID viewHash,int viewSize) {
        Meta view(int wanted) {
            return profile==wanted ? new Meta(viewHash,source.visible,source.empty,source.live,source.epoch,viewSize) : source;
        }
        byte[] pack() {
            return ByteBuffer.allocate(52).put(source.pack()).put((byte)profile)
                    .putLong(viewHash.getMostSignificantBits()).putLong(viewHash.getLeastSignificantBits())
                    .putInt(viewSize).array();
        }
        static Index unpack(byte[] bytes) {
            if (bytes.length!=52) throw new IllegalArgumentException("invalid LOD row");
            var in=ByteBuffer.wrap(bytes).position(31);
            var row=new Index(Meta.unpack(Arrays.copyOf(bytes,31)),in.get()&255,
                    new UUID(in.getLong(),in.getLong()),in.getInt());
            if (row.profile>3 || row.viewSize<10 || row.viewSize>SectionCodec.MAX_WIRE)
                throw new IllegalArgumentException("invalid LOD projection");
            return row;
        }
    }
    private record Write(Blob source,Blob view,byte[] stored,Index index) {}
    private record Read(Table table,SectionKey key,UUID hash) {}
    private final java.util.function.Supplier<SyncConfig> settings;
    private final String sampling;
    private int projection;
    private long lastFlush=System.nanoTime();
    final Path path;
    private MVStore db;
    final Map<String,Table> tables=new HashMap<>();
    private final ThreadPoolExecutor readers;
    private final Set<Read> fetching=ConcurrentHashMap.newKeySet();
    private final Map<Read,Blob> hot;
    private final Map<Read,Long> retryAfter=Collections.synchronizedMap(new LinkedHashMap<>() {
        protected boolean removeEldestEntry(Map.Entry<Read,Long> e) { return size()>4096; }
    });
    private final AtomicLong lastWarning=new AtomicLong();
    volatile long bytes,free;
    volatile boolean failed,guard;
    private int pending;
    private long stagedBytes,stagedRoots;
    private volatile long commits;

    LodStore(Path path,SyncConfig config,List<Dimension> dimensions) throws IOException {
        this.path=path;
        settings=config.source();
        sampling=sampling(config);
        projection=FarView.signature(config);
        readers=new ThreadPoolExecutor(config.readWorkers,config.readWorkers,0,TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.min(256,config.blobCacheLimit/2)),
                Thread.ofPlatform().daemon().priority(Thread.MIN_PRIORITY).name("LOD read ",0).factory());
        int capacity=config.blobCacheLimit;
        hot=Collections.synchronizedMap(new LinkedHashMap<>(128,.75f,true) {
            protected boolean removeEldestEntry(Map.Entry<Read,Blob> e) { return size()>capacity; }
        });
        Files.createDirectories(path.getParent());
        if (!Files.exists(path) && !space(65536)) throw new IOException("disk guard before creating "+path);
        try {
            open(dimensions);
        } catch (RuntimeException bad) {
            if (bad instanceof MVStoreException e && e.getErrorCode()!=DataUtils.ERROR_FILE_CORRUPT &&
                    e.getErrorCode()!=DataUtils.ERROR_CHUNK_NOT_FOUND && e.getErrorCode()!=DataUtils.ERROR_BLOCK_NOT_FOUND) throw bad;
            if (!(bad instanceof MVStoreException || bad instanceof IllegalArgumentException)) throw bad;
            var backup=path.resolveSibling(path.getFileName()+"."+System.currentTimeMillis()+".corrupt");
            Files.move(path,backup);
            SyncMod.LOG.warn("LOD incompatible or corrupt store saved at {}",backup,bad);
            tables.clear();
            if (!space(65536)) throw new IOException("disk guard rebuilding "+path);
            open(dimensions);
        }
        if (config.compactStoreOnStartup && refreshPending==0 && compactSnapshot()) {
            db.closeImmediately();
            tables.clear();
            open(dimensions);
        }
    }

    // Opt-in maintenance before readers/writer start. Keep the original locked
    // and intact until a smaller sibling has been synced, reopened and compared.
    private boolean compactSnapshot() {
        long before=bytes;
        if (!space(before+(16L<<20))) {
            warn("insufficient headroom for startup compaction",null);
            return false;
        }
        Path scratch=null;
        boolean moved=false;
        try {
            scratch=Files.createTempFile(path.getParent(),"lod-compact-",".mv");
            var copy=new MVStore.Builder().fileName(scratch.toString()).autoCommitDisabled().cacheSize(16).open();
            try {
                for (String name:db.getMapNames()) {
                    var source=db.openMap(name);
                    var target=copy.openMap(name);
                    for (var entry:source.entrySet()) {
                        target.put(entry.getKey(),entry.getValue());
                        if (copy.getUnsavedMemory()>8<<20) {
                            if (!space(16L<<20) || Files.size(scratch)>=before) return false;
                            copy.commit();
                        }
                    }
                }
                if (!space(16L<<20)) return false;
                copy.commit();
                copy.sync();
            } finally { copy.closeImmediately(); }
            long after=Files.size(scratch);
            if (after>=before) return false;
            try (var check=new MVStore.Builder().fileName(scratch.toString()).readOnly().cacheSize(16).open()) {
                if (!db.getMapNames().equals(check.getMapNames())) throw new IOException("map set mismatch");
                long rows=0;
                for (String name:db.getMapNames()) {
                    var source=db.openMap(name);
                    var target=check.openMap(name);
                    if (source.sizeAsLong()!=target.sizeAsLong()) throw new IOException("map size mismatch "+name);
                    for (var entry:source.entrySet()) {
                        if (!Objects.deepEquals(entry.getValue(),target.get(entry.getKey())))
                            throw new IOException("map content mismatch "+name);
                        rows++;
                    }
                }
                Files.move(scratch,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                moved=true;
                SyncMod.LOG.info("LOD compact verified rows={} bytesBefore={} bytesAfter={}",rows,before,after);
            }
        } catch (IOException | RuntimeException e) {
            warn("startup compaction failed",e);
        } finally {
            if (!moved && scratch!=null) try { Files.deleteIfExists(scratch); }
            catch (IOException e) { warn("cannot remove compaction scratch file "+scratch,e); }
        }
        return moved;
    }

    private void open(List<Dimension> dimensions) throws IOException {
        boolean fresh=Files.notExists(path);
        if (!fresh && Files.size(path)<8192) throw new IllegalArgumentException("truncated MVStore");
        db=new MVStore.Builder().fileName(path.toString()).autoCommitDisabled().cacheSize(32).open();
        try {
            MVMap<String,String> header=db.openMap("header");
            if (fresh) {
                header.put("schemaVersion","3");
                header.put("sampling",sampling);
                header.put("mipRuleVersion","1");
            }
            if (!"3".equals(header.get("schemaVersion")) || !sampling.equals(header.get("sampling")))
                throw new IOException("refusing incompatible LOD schema or sampling policy");
            if (!"1".equals(header.get("mipRuleVersion")))
                throw new IllegalArgumentException("mipRuleVersion mismatch");
            for (var dim:dimensions) {
                String key="dimension/"+dim.id;
                String value=dim.id+" minY="+dim.minY+" height="+dim.height;
                if (!header.containsKey(key)) {
                    if (db.hasMap("meta/"+dim.id)) throw new IllegalArgumentException("missing dimension header");
                    header.put(key,value);
                }
                if (!value.equals(header.get(key))) throw new IllegalArgumentException("incompatible "+key);
                tables.put(dim.id,new Table(dim.id));
            }
            refreshPending=tables.values().stream().mapToInt(Table::outstanding).sum();
            if (db.hasUnsavedChanges()) {
                if (!space(65536)) throw new IOException("disk guard on header");
                db.commit();
                db.sync();
            }
            space(0);
        } catch (RuntimeException | IOException e) {
            db.closeImmediately();
            throw e;
        }
    }

    static boolean allowed(SyncConfig c,long size,long usable,long reserve) {
        return size<c.maxStoreBytes && reserve<=c.maxStoreBytes-size && usable>=c.minFreeDiskBytes &&
                reserve<=usable-c.minFreeDiskBytes;
    }
    boolean space(long reserve) {
        try {
            free=Files.getFileStore(path.getParent()).getUsableSpace();
            bytes=Files.exists(path)?Files.size(path):0;
            return allowed(settings.get(),bytes,free,reserve);
        } catch (IOException e) { warn("cannot measure disk",e); return false; }
    }
    void warn(String message,Throwable error) {
        long now=System.currentTimeMillis(), prev=lastWarning.get();
        if (now-prev>30000 && lastWarning.compareAndSet(prev,now))
            SyncMod.LOG.warn("LOD {} path={} bytes={} free={}",message,path,bytes,free,error);
    }

    final class Table {
        private final MVMap<Long,byte[]> meta,blobs,progress,rootViews;
        private final MVMap<Long,Long> columns;
        private final Map<SectionKey,Write> staged=new HashMap<>();
        private final Map<Long,byte[]> checkpoints=new HashMap<>();
        private final Map<Long,Long> sources=new HashMap<>();
        // Server thread drains whole transactions before planning, never holds an I/O lock.
        private Map<SectionKey,Meta> published=new HashMap<>();
        private final ArrayDeque<SectionKey> outdated=new ArrayDeque<>();
        private Long nextProjection;
        private int remaining;
        final AtomicLong reads=new AtomicLong();

        Table(String id) {
            meta=db.openMap("meta/"+id);
            blobs=db.openMap("blobs/"+id);
            rootViews=db.openMap("root_views/"+id);
            progress=db.openMap("prewarm_state/"+id);
            columns=db.openMap("column_source/"+id);
            if (meta.sizeAsLong()!=blobs.sizeAsLong()) throw new IllegalArgumentException("incomplete LOD tables");
            var index=new HashMap<SectionKey,Meta>();
            meta.forEach((k,b)->{
                var key=SectionKey.unpack(k);
                if (key.level()==0) throw new IllegalArgumentException("persistent L0");
                Index row=Index.unpack(b);
                int profile=FarView.profile(key.level(),settings.get());
                if (row.profile!=profile) outdated.add(key);
                index.put(key,row.view(profile));
            });
            published=index;
        }
        void drain(java.util.function.BiConsumer<SectionKey,Meta> consumer) {
            Map<SectionKey,Meta> batch;
            synchronized (this) {
                if (published.isEmpty()) return;
                batch=published;
                published=new HashMap<>();
            }
            batch.forEach(consumer);
        }
        byte[] checkpoint(long region) { return checkpoints.containsKey(region)?checkpoints.get(region):progress.get(region); }
        void checkpoint(long region,byte[] data) {
            checkpoints.put(region,data);
            pending++;
        }
        // Positive epoch = LIVE, negative = PREWARM. A durable live observation wins
        // over a disk scan even after restart, until another live snapshot replaces it.
        boolean live(long pos) {
            Long stamp=sources.containsKey(pos)?sources.get(pos):columns.get(pos);
            return stamp!=null && stamp>0;
        }
        int previousTop(long pos) {
            Long stamp=sources.containsKey(pos)?sources.get(pos):columns.get(pos);
            return stamp==null?-257:(int)(Math.abs(stamp)&511)-256;
        }
        private Write prepare(SectionKey key,Blob source,boolean live,long epoch,SyncConfig c) {
            try {
                int profile=FarView.profile(key.level(),c);
                Blob view=FarView.project(source,profile);
                var m=new Meta(source.hash(),source.visible(),source.empty(),live,epoch,source.wire().length);
                return new Write(source,view,SectionCodec.compact(source),new Index(m,profile,view.hash(),view.wire().length));
            } catch (IOException e) { throw new UncheckedIOException(e); }
        }
        // L4 dominates the distant horizon. Cache its final bytes only when they differ
        // from the canonical body. The optional cache is never an input to a later paste.
        private boolean keepRoot(SectionKey key,Write w) {
            return key.level()==4 && !w.source.hash().equals(w.view.hash());
        }
        private int rootCost(SectionKey key,Write w) {
            return w!=null && keepRoot(key,w)?w.view.wire().length:0;
        }
        private void stageOne(SectionKey key,Write w) {
            var old=staged.put(key,w);
            stagedBytes+=w.stored.length-(old==null?0:old.stored.length);
            stagedRoots+=rootCost(key,w)-rootCost(key,old);
        }
        void stage(Map<SectionKey,Blob> changed,Map<Long,Integer> tops,boolean live) {
            stage(changed,tops,live,Runnable::run);
        }
        void stage(Map<SectionKey,Blob> changed,Map<Long,Integer> tops,boolean live,Executor analysis) {
            long now=System.currentTimeMillis();
            var keys=List.copyOf(changed.keySet());
            var c=projectionSettings();
            var batch=Background.map(analysis,keys,key->prepare(key,changed.get(key),live,now,c));
            tops.forEach((pos,top)->{
                long stamp=(now<<9)|(top+256);
                sources.put(pos,live?stamp:-stamp);
            });
            for (int i=0;i<keys.size();i++) stageOne(keys.get(i),batch.get(i));
            pending+=Math.max(1,changed.size());
        }
        Blob restore(SectionKey key) {
            Write w=staged.get(key);
            if (w!=null) return w.source;
            byte[] raw=meta.get(key.packed());
            if (raw==null) return null;
            try { return load(Index.unpack(raw).source,blobs.get(key.packed())); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }
        private Blob load(Meta m,byte[] data) throws IOException {
            if (data==null) throw new IOException("missing LOD frame");
            Blob b=SectionCodec.expand(m.hash,data);
            if (b.visible()!=m.visible || b.empty()!=m.empty || b.wire().length!=m.wireSize)
                throw new IOException("inconsistent LOD frame");
            return b;
        }
        // Walk the index in bounded writer slices. Never retain a stale MVStore cursor across commits.
        void reproject() {
            nextProjection=meta.isEmpty()?null:meta.firstKey();
            remaining=meta.size();
            outdated.clear();
            outdated.addAll(staged.keySet());
        }
        int outstanding() { return remaining+outdated.size(); }
        private void refresh(SyncConfig c) {
            for (int i=0;i<8 && (!outdated.isEmpty() || nextProjection!=null);i++) {
                SectionKey key;
                if (!outdated.isEmpty()) key=outdated.removeFirst();
                else {
                    key=SectionKey.unpack(nextProjection);
                    nextProjection=meta.higherKey(nextProjection);
                    remaining=nextProjection==null?0:Math.max(1,remaining-1);
                }
                try {
                    Write w=staged.get(key);
                    var row=w==null?Index.unpack(meta.get(key.packed())):w.index;
                    if (row.profile==FarView.profile(key.level(),c)) continue;
                    stageOne(key,prepare(key,restore(key),row.source.live,row.source.epoch,c));
                    pending++;
                } catch (RuntimeException bad) { warn("cannot update projection "+key,bad); }
            }
        }
        boolean coolingDown(SectionKey key,Meta expected) {
            Long until=retryAfter.get(new Read(this,key,expected.hash));
            return until!=null && System.nanoTime()-until<0;
        }
        Blob request(SectionKey key,Meta expected) {
            var read=new Read(this,key,expected.hash);
            Blob cached=hot.get(read);
            if (cached!=null || db.isClosed()) return cached;
            var retry=retryAfter.get(read);
            if ((retry!=null && System.nanoTime()-retry<0) || !fetching.add(read)) return null;
            try {
                readers.execute(()->{
                    try {
                        Index row;
                        byte[] stored,root=null;
                        int profile;
                        synchronized (db) {
                            byte[] raw=meta.get(key.packed());
                            if (raw==null) return;
                            row=Index.unpack(raw);
                            // Existing manifests stay readable until the writer publishes their replacement.
                            profile=row.profile;
                            if (!row.view(profile).hash.equals(expected.hash) && !row.source.hash.equals(expected.hash)) return;
                            if (settings.get().persistRootViews && key.level()==4 && !row.source.hash.equals(expected.hash))
                                root=rootViews.get(key.packed());
                            stored=root==null?blobs.get(key.packed()):null;
                        }
                        Blob blob=null;
                        if (root!=null) {
                            try { blob=load(expected,root); }
                            catch (IOException badCache) {
                                warn("invalid root cache, rebuilding "+key,badCache);
                                synchronized (db) { stored=blobs.get(key.packed()); }
                            }
                        }
                        if (blob==null) {
                            Meta original=row.source;
                            if (original.hash.equals(expected.hash)) blob=load(original,stored);
                            else {
                                if (stored==null || stored.length!=original.wireSize) throw new IOException("invalid LOD length");
                                var source=new Blob(original.hash,stored,original.visible,original.empty);
                                blob=FarView.project(source,profile,false);
                                if (!blob.hash().equals(expected.hash)) throw new IOException("projection mismatch");
                            }
                        }
                        retryAfter.remove(read);
                        hot.put(read,blob);
                        reads.incrementAndGet();
                    } catch (RuntimeException | IOException e) {
                        retryAfter.put(read,System.nanoTime()+TimeUnit.SECONDS.toNanos(10));
                        warn("cold read failed "+key,e);
                    }
                    finally { fetching.remove(read); }
                });
            } catch (RejectedExecutionException full) { fetching.remove(read); }
            return null;
        }
        private void write(boolean persistRoots) {
            staged.forEach((k,w)->{
                blobs.put(k.packed(),w.stored);
                if (persistRoots && keepRoot(k,w)) rootViews.put(k.packed(),w.view.wire());
                else if (k.level()==4) rootViews.remove(k.packed());
                meta.put(k.packed(),w.index.pack());
            });
            progress.putAll(checkpoints);
            columns.putAll(sources);
        }
        private void publish() {
            var delta=new HashMap<SectionKey,Meta>();
            staged.forEach((key,w)->{
                delta.put(key,w.index.view(w.index.profile));
                hot.put(new Read(this,key,w.view.hash()),w.view);
            });
            // Coalesce by key while a dedicated server is paused for lack of players.
            synchronized (this) { published.putAll(delta); }
            staged.clear();
            checkpoints.clear();
            sources.clear();
        }
    }

    private volatile int refreshPending;
    // Use one policy per batch, including when an operator toggles a setting twice between timer ticks.
    private SyncConfig projectionSettings() {
        var c=settings.get();
        int wanted=FarView.signature(c);
        if (projection!=wanted) {
            projection=wanted;
            tables.values().forEach(Table::reproject);
            refreshPending=tables.values().stream().mapToInt(Table::outstanding).sum();
        }
        return c;
    }
    void refresh() {
        var c=projectionSettings();
        if (!writable() || refreshPending==0 || !space(1L<<20)) return;
        tables.values().forEach(t->t.refresh(c));
        refreshPending=tables.values().stream().mapToInt(Table::outstanding).sum();
        if (refreshPending==0) flush();
        else maybeFlush();
    }
    // Writer only. The same timer runs even while empty-world ticking is suspended.
    void maintain(long now,boolean changed) {
        var c=settings.get();
        if (changed || now-lastFlush>=TimeUnit.SECONDS.toNanos(c.persistFlushSeconds)) {
            lastFlush=now;
            if (pending!=0) flush();
            else if (!failed) guard=!space(1L<<20);
        }
    }
    boolean writable() { return !failed && !guard; }
    void maybeFlush() {
        if (pending>=settings.get().persistCommitBatch || stagedBytes+stagedRoots>=8L<<20 || guard) flush();
    }
    void flush() {
        if (failed || pending==0) return;
        // Leave headroom for copy-on-write map pages and the chunk header/footer.
        boolean persistRoots=settings.get().persistRootViews;
        guard=!space((1L<<20)+2*(stagedBytes+(persistRoots?stagedRoots:0))+32768L*pending);
        if (guard) { warn("DISK_GUARD, holding previous commit",null); return; }
        try {
            synchronized (db) {
                tables.values().forEach(t->t.write(persistRoots));
                db.commit();
                db.sync();
            }
            tables.values().forEach(Table::publish);
            commits++;
            pending=0;
            stagedBytes=stagedRoots=0;
            space(0);
        } catch (RuntimeException error) {
            failed=true;
            warn("commit failed, stopped writing",error);
            try { if (!db.isClosed()) db.rollback(); }
            catch (RuntimeException rollback) { SyncMod.LOG.warn("LOD rollback failed for {}",path,rollback); }
        }
    }
    String info() {
        var c=settings.get();
        return "persistence=true sampling="+sampling+status()+" maxStoreBytes="+c.maxStoreBytes+
                " minFreeDiskBytes="+c.minFreeDiskBytes+" compactStoreOnStartup="+c.compactStoreOnStartup;
    }
    String status() {
        return " db="+path+" bytes="+bytes+" free="+free+" commits="+commits+" hotBlob="+hot.size()+
                " refreshPending="+refreshPending+" readsPending="+fetching.size()+" failed="+failed+" diskGuard="+guard;
    }
    void stopReaders() {
        readers.shutdown();
        SyncMod.await(readers);
    }
    public void close() {
        stopReaders();
        try {
            flush();
            if (pending>0) SyncMod.LOG.warn("LOD closing with {} uncommitted operations at {}",pending,path);
        } finally { db.closeImmediately(); } // no implicit commit or unbudgeted close-time compaction
    }
}
