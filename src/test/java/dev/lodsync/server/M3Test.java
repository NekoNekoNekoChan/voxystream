package dev.lodsync.server;

import com.mojang.serialization.Lifecycle;
import dev.lodsync.SyncConfig;
import dev.lodsync.core.*;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.h2.mvstore.MVStore;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;

public class M3Test {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    static Anvil.Context context;
    static final String ID="minecraft:overworld";
    private final SyncConfig config=new SyncConfig();
    private Path root,path;
    @BeforeClass public static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var biomes=new MappedRegistry<Biome>(Registries.BIOME,Lifecycle.stable());
        var lookup=VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        for (var key:List.of(Biomes.PLAINS,Biomes.DESERT))
            biomes.register(key,lookup.getOrThrow(key).value(),RegistrationInfo.BUILT_IN);
        var registry=new RegistryAccess.ImmutableRegistryAccess(List.of(biomes.freeze()));
        context=new Anvil.Context(LevelHeightAccessor.create(0,64),PalettedContainerFactory.create(registry),true);
    }
    @Before public void init() {
        root=temp.getRoot().toPath();
        path=root.resolve("lod_v1.mv");
        config.minFreeDiskBytes=0;
    }
    private LodStore open() throws IOException {
        return new LodStore(path,config,List.of(new LodStore.Dimension(ID,0,64)));
    }
    private static Pyramid.Snapshot tile(int x,int z,Block block,int light) {
        var section=new LevelChunkSection(context.factory());
        section.setBlockState(15,15,15,block.defaultBlockState());
        return new Pyramid.Snapshot(SectionPos.of(x,0,z),section,new DataLayer(light),new DataLayer(11));
    }
    @Test public void evictReopenAndMergeSiblings() throws Exception {
        var original=List.of(tile(-4,-4,Blocks.STONE,2),tile(-3,-3,Blocks.WATER,4),tile(-17,-3,Blocks.GRASS_BLOCK,7));
        var change=List.of(tile(-4,-4,Blocks.OAK_LEAVES,12));
        var reference=new Pyramid();
        var expected=new HashMap<>(reference.apply(original).changed());
        var first=new HashMap<>(expected);
        expected.putAll(reference.apply(change).changed());
        var index=new HashMap<SectionKey,LodStore.Meta>();
        try (var db=open()) {
            var t=db.tables.get(ID);
            var pyramid=new Pyramid(t,1);
            t.stage(pyramid.apply(original).changed(),Map.of(),false);
            assertEquals(1,pyramid.gridCount);
            t.drain(index::put);
            assertTrue(index.isEmpty());
            db.flush();
            t.drain(index::put);
            assertEquals(first.size(),index.size());
            assertTrue(pyramid.apply(original).changed().isEmpty());
        }
        index.clear();
        try (var db=open()) {
            var t=db.tables.get(ID);
            t.drain(index::put);
            for (var e:first.entrySet()) {
                var m=index.get(e.getKey());
                assertEquals(e.getValue().hash(),m.hash());
                assertFalse(m.live());
                assertNull(t.request(e.getKey(),m));
                for (int i=0;i<200 && t.request(e.getKey(),m)==null;i++) Thread.sleep(5);
                assertArrayEquals(e.getValue().wire(),t.request(e.getKey(),m).wire());
            }
            var pyramid=new Pyramid(t,1);
            var updates=pyramid.apply(change).changed();
            assertEquals(4,updates.size());
            t.stage(updates,Map.of(),true);
            db.flush();
            t.drain(index::put);
            for (var e:expected.entrySet()) {
                assertEquals(e.getValue().hash(),index.get(e.getKey()).hash());
                assertArrayEquals(e.getValue().wire(),t.restore(e.getKey()).wire());
            }
        }
    }

    @Test public void abortedCommitAndGuardPreserveLastManifest() throws Exception {
        var data=new Pyramid().apply(List.of(tile(0,0,Blocks.STONE,3))).changed();
        var index=new HashMap<SectionKey,LodStore.Meta>();
        try (var db=open()) {
            var t=db.tables.get(ID);
            t.stage(data,Map.of(),false);
            db.flush();
            t.drain(index::put);
            config.maxStoreBytes=1;
            t.stage(new Pyramid().apply(List.of(tile(0,0,Blocks.DIRT,5))).changed(),Map.of(),true);
            db.flush();
            assertTrue(db.guard);
            t.drain((k,m)->fail("uncommitted"));
        }
        config.maxStoreBytes=1L<<30;
        try (var db=open()) {
            db.tables.get(ID).drain((k,m)->assertEquals(index.get(k),m));
            for (var k:data.keySet()) assertEquals(data.get(k).hash(),db.tables.get(ID).restore(k).hash());
        }
    }

    @Test public void quarantineMismatchAndDamage() throws Exception {
        try (var ignored=open()) {}
        try (var mv=MVStore.open(path.toString())) { mv.openMap("header").put("mipRuleVersion","2"); mv.commit(); }
        try (var db=open()) { assertFalse(db.failed); }
        Files.write(path,new byte[16384]);
        try (var db=open()) { assertFalse(db.failed); }
        try (var stream=Files.list(root)) { assertEquals(2,stream.filter(p->p.toString().endsWith(".corrupt")).count()); }
    }

    @Test public void liveFenceSurvivesRestart() throws Exception {
        long key=ChunkPos.asLong(1,2);
        var stale=Map.of(key,List.of(tile(1,2,Blocks.SAND,0)));
        try (var db=open()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            cache.loaded.add(key);
            assertEquals(1,cache.apply(stale,false));
            cache.loaded.clear();
            assertEquals(0,cache.apply(Map.of(key,List.of(tile(1,2,Blocks.STONE,15))),true));
            assertEquals(1,cache.apply(stale,false));
        }
        try (var db=open()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            assertEquals(1,cache.apply(stale,false));
            assertEquals(4,cache.published.size());
            assertTrue(cache.published.values().stream().allMatch(LodStore.Meta::live));
        }
    }

    @Test public void controlsAndCheckpoint() {
        var ctl=new Prewarm.Control();
        assertEquals(Prewarm.State.RUNNING,ctl.gate(config,25,0,0,true));
        assertEquals(Prewarm.State.YIELDING_LOAD,ctl.gate(config,25.1,0,0,true));
        assertEquals(Prewarm.State.YIELDING_LOAD,ctl.gate(config,1,1,0,true));
        config.prewarmWhenPlayersOnline=false;
        assertEquals(Prewarm.State.YIELDING_LOAD,ctl.gate(config,1,0,1,true));
        config.minFreeDiskBytes=100;
        assertFalse(LodStore.allowed(config,0,99,0));
        assertFalse(LodStore.allowed(config,config.maxStoreBytes,100,0));
        assertEquals(Prewarm.State.DISK_GUARD,ctl.gate(config,1,0,0,false));
        ctl.pause();
        assertEquals(Prewarm.State.PAUSED,ctl.gate(config,1,0,0,true));
        ctl.resume();
        assertEquals(Prewarm.State.RUNNING,ctl.gate(config,1,0,0,true));
        ctl.cancel();
        ctl.resume();
        assertEquals(Prewarm.State.IDLE,ctl.gate(config,1,0,0,true));
        var r=new Prewarm.Region(-1,-1,5,8192,0);
        var bits=new BitSet();
        bits.set(1,900);
        assertEquals(bits,r.resume(r.checkpoint(bits)));
        bits.set(0,1024);
        assertEquals(1024,r.resume(r.checkpoint(bits)).cardinality());
        assertTrue(new Prewarm.Region(-1,-1,6,8192,0).resume(r.checkpoint(bits)).isEmpty());
    }

    static CompoundTag nbt(int x,int z,String status) {
        var tag=new CompoundTag();
        tag.putInt("DataVersion",SharedConstants.getCurrentVersion().dataVersion().version());
        tag.putInt("xPos",x);
        tag.putInt("zPos",z);
        tag.putString("Status",status);
        var section=new CompoundTag();
        section.putByte("Y",(byte)0);
        var states=new CompoundTag();
        var stone=new CompoundTag();
        stone.putString("Name","minecraft:stone");
        var palette=new ListTag();
        palette.add(stone);
        states.put("palette",palette);
        section.put("block_states",states);
        section.putByteArray("BlockLight",new DataLayer(7).getData());
        var sections=new ListTag();
        sections.add(section);
        tag.put("sections",sections);
        return tag;
    }
    private Path region(int x,int z,int id,boolean external,CompoundTag nbt) throws IOException {
        byte[] bytes=compressedNbt(id,nbt);
        var buf=ByteBuffer.allocate(12288);
        buf.putInt(4*((x&31)+32*(z&31)),513);
        buf.position(8192);
        if (external) {
            buf.putInt(1).put((byte)(128|id));
            Files.write(root.resolve("c."+x+"."+z+".mcc"),bytes);
        } else buf.putInt(1+bytes.length).put((byte)id).put(bytes);
        return Files.write(root.resolve("r."+(x>>5)+"."+(z>>5)+".mca"),buf.array());
    }
    static byte[] compressedNbt(int id,CompoundTag nbt) throws IOException {
        var out=new ByteArrayOutputStream();
        try (var data=new DataOutputStream(RegionFileVersion.fromId(id).wrap(out))) { NbtIo.write(nbt,data); }
        return out.toByteArray();
    }

    @Test public void openRegionMayOmitOnlyTrailingPadding() throws Exception {
        var tag=nbt(0,0,"minecraft:full");
        var path=region(0,0,2,false,tag);
        byte[] padded=Files.readAllBytes(path);
        int end=8192+4+ByteBuffer.wrap(padded).getInt(8192);
        assertTrue(end<padded.length);
        Files.write(path,Arrays.copyOf(padded,end));
        try (var disk=new Anvil(root,0,0)) {
            assertEquals(tag,disk.read(0,0));
        }
        for (int limit:new int[]{end-1,8192+4,8192+2}) {
            Files.write(path,Arrays.copyOf(padded,limit));
            try (var disk=new Anvil(root,0,0)) {
                assertThrows(EOFException.class,()->disk.read(0,0));
            }
        }
    }

    @Test public void diskAndLiveHashesAllCompressions() throws Exception {
        for (int id=1;id<=4;id++) {
            int x=id%2==0?-33:33,z=id%2==0?-1:67;
            var path=region(x,z,id,id==1 || id==4,nbt(x,z,id==1?"full":"minecraft:full"));
            var paths=new ArrayList<>(List.of(path));
            if (id==1 || id==4) paths.add(root.resolve("c."+x+"."+z+".mcc"));
            var before=new ArrayList<byte[]>();
            var times=new ArrayList<java.nio.file.attribute.FileTime>();
            for (var p:paths) { before.add(Files.readAllBytes(p)); times.add(Files.getLastModifiedTime(p)); }
            try (var disk=new Anvil(root,x>>5,z>>5)) {
                var fromDisk=context.parse(disk.read(x,z));
                var section=new LevelChunkSection(context.factory());
                for (int i=0;i<4096;i++) section.setBlockState(i&15,i>>8,i>>4&15,Blocks.STONE.defaultBlockState());
                var fromLive=Anvil.snapshots(new ChunkPos(x,z),0,new LevelChunkSection[]{section,new LevelChunkSection(context.factory())},
                        true,(layer,j)->j==0 && layer==LightLayer.BLOCK?new DataLayer(7):null,true);
                assertEquals(2,fromDisk.size());
                assertEquals(15,fromDisk.getLast().sky().get(0,0,0));
                assertNull(fromDisk.getFirst().sky());
                var a=new Pyramid().apply(fromDisk).changed();
                var b=new Pyramid().apply(fromLive).changed();
                assertEquals(4,a.size());
                b.forEach((k,v)->assertEquals(v.hash(),a.get(k).hash()));
            }
            for (int i=0;i<paths.size();i++) {
                assertEquals(times.get(i),Files.getLastModifiedTime(paths.get(i)));
                assertArrayEquals(before.get(i),Files.readAllBytes(paths.get(i)));
            }
        }
    }

    @Test public void rejectInvalidAndNonFull() throws Exception {
        var tag=nbt(-1,0,"minecraft:structure_starts");
        var path=region(-1,0,2,false,tag);
        try (var file=new Anvil(root,-1,0)) {
            assertTrue(context.parse(file.read(-1,0)).isEmpty());
            assertNull(file.read(-2,0));
        }
        tag.putString("Status","minecraft:full");
        tag.putInt("DataVersion",SharedConstants.getCurrentVersion().dataVersion().version()-1);
        assertEquals(Anvil.Status.OLD_VERSION,Anvil.status(tag));
        region(-1,0,2,false,nbt(0,0,"full"));
        try (var file=new Anvil(root,-1,0)) { assertThrows(IOException.class,()->file.read(-1,0)); }
        for (int pointer:new int[]{1,257,512,515,Integer.MAX_VALUE}) {
            var buf=ByteBuffer.allocate(12288);
            buf.putInt(31*4,pointer);
            Files.write(path,buf.array());
            try (var file=new Anvil(root,-1,0)) { assertThrows(IOException.class,()->file.read(-1,0)); }
        }
        Files.write(path,new byte[8191]);
        assertThrows(IOException.class,()->new Anvil(root,-1,0));
    }

    @Test public void offlineScanCompletesAndRestartsWithoutReadingDone() throws Exception {
        config.prewarmMaxRegions=1;
        config.prewarmIdleChunksPerSec=128;
        region(-1,-1,2,false,nbt(-1,-1,"minecraft:full"));
        for (int i=0;i<2;i++) {
            try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
                var cache=new DimensionCache();
                cache.attach(db,ID,context);
                try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                    warm.start(Prewarm.Scope.configured(config));
                    for (int j=0;j<500 && !warm.status().contains("DONE");j++) Thread.sleep(10);
                    assertTrue(warm.status(),warm.status().contains("DONE"));
                    assertTrue(warm.status(),warm.status().contains("unchanged="+i));
                    assertTrue(warm.status(),warm.status().contains("scanned="+(1-i)));
                }
                cache.drain();
                assertEquals(4,cache.published.size());
            }
        }
    }

    @Test public void highTerrainRemovalAndLightOnlyChange() throws Exception {
        long key=ChunkPos.asLong(0,0);
        var top=tile(0,0,Blocks.WATER,9);
        var high=new Pyramid.Snapshot(SectionPos.of(0,3,0),top.blocks(),top.block(),top.sky());
        try (var db=open()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            cache.apply(Map.of(key,List.of(tile(0,0,Blocks.STONE,1),high)),true);
        }
        try (var db=open()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            cache.apply(Map.of(key,List.of(tile(0,0,Blocks.STONE,1))),true);
            db.flush();
            cache.drain();
            var before=new HashMap<>(cache.published);
            cache.apply(Map.of(key,List.of(tile(0,0,Blocks.STONE,14))),true);
            db.flush();
            cache.drain();
            for (int l=1;l<=4;l++) {
                var k=SectionKey.at(l,0,0,0);
                var b=cache.table.restore(k);
                assertNotEquals(before.get(k).hash(),b.hash());
                var decoded=SectionCodec.decode(b.hash(),b.wire());
                assertFalse(Arrays.stream(decoded.palette()).anyMatch(n->n.contains("water")));
                assertEquals(0xeb,decoded.light()[k.patchStart(0,0,0)]&255);
            }
        }
    }

    @Test public void biomeAndCrossBoundaryFluidLightChanges() throws Exception {
        var tag=nbt(3,0,"minecraft:full");
        // Use a biome-tinted material. M5 intentionally coalesces stone across biomes.
        tag.getListOrEmpty("sections").getCompound(0).orElseThrow().getCompound("block_states").orElseThrow()
                .getListOrEmpty("palette").getCompound(0).orElseThrow().putString("Name","minecraft:grass_block");
        var baseline=context.parse(tag);
        var biomes=new CompoundTag();
        var ids=new ListTag();
        ids.add(StringTag.valueOf("minecraft:desert"));
        biomes.put("palette",ids);
        tag.getListOrEmpty("sections").getCompound(0).orElseThrow().put("biomes",biomes);
        var desert=context.parse(tag);
        var ref=new Pyramid();
        ref.apply(baseline);
        var changed=ref.apply(desert).changed();
        assertEquals(4,changed.size());
        for (var b:changed.values())
            assertTrue(Arrays.stream(SectionCodec.decode(b.hash(),b.wire()).palette()).anyMatch(s->s.endsWith("|minecraft:desert")));
        // x=3/4 crosses an L1 boundary and shares the coarser parents.
        var initial=List.of(tile(3,0,Blocks.WATER,3),tile(4,0,Blocks.WATER,1));
        var update=List.of(tile(3,0,Blocks.AIR,0),tile(4,0,Blocks.WATER,12));
        var expected=new Pyramid().apply(update).changed();
        try (var db=open()) {
            var t=db.tables.get(ID);
            t.stage(new Pyramid(t,1).apply(initial).changed(),Map.of(),false);
            db.flush();
            t.stage(new Pyramid(t,1).apply(update).changed(),Map.of(),true);
            db.flush();
            assertEquals(5,expected.size());
            expected.forEach((k,b)->assertEquals(b.hash(),t.restore(k).hash()));
        }
    }

    @Test public void rejectBadLengthsCompressionAndMalformedNbt() throws Exception {
        var tag=nbt(0,0,"full");
        var path=region(0,0,2,false,tag);
        byte[] good=Files.readAllBytes(path);
        for (int length:new int[]{0,-1,4093,Integer.MAX_VALUE}) {
            Files.write(path,ByteBuffer.wrap(good.clone()).putInt(8192,length).array());
            try (var file=new Anvil(root,0,0)) { assertThrows(IOException.class,()->file.read(0,0)); }
        }
        for (int type:new int[]{0,5,127,130}) {
            Files.write(path,ByteBuffer.wrap(good.clone()).put(8196,(byte)type).array());
            try (var file=new Anvil(root,0,0)) { assertThrows(IOException.class,()->file.read(0,0)); }
        }
        good[8197]^=1;
        Files.write(path,good);
        try (var file=new Anvil(root,0,0)) { assertThrows(IOException.class,()->file.read(0,0)); }
        tag.getListOrEmpty("sections").getCompound(0).orElseThrow().putByteArray("SkyLight",new byte[2047]);
        assertThrows(IOException.class,()->context.parse(tag));
        tag.putInt("DataVersion",SharedConstants.getCurrentVersion().dataVersion().version()+1);
        assertEquals(Anvil.Status.FUTURE_VERSION,Anvil.status(tag));
    }

    @Test public void regionErrorDoesNotStopLaterRegion() throws Exception {
        Files.write(root.resolve("r.0.0.mca"),new byte[0]);
        region(32,0,2,true,nbt(32,0,"minecraft:full"));
        config.prewarmOrder="center";
        config.prewarmMaxRegions=2;
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.start(Prewarm.Scope.configured(config));
                for (int j=0;j<500 && !warm.status().contains("DONE");j++) Thread.sleep(10);
                assertTrue(warm.status(),warm.status().contains("regions=2/2"));
                assertTrue(warm.status(),warm.status().contains("bad=1"));
                assertTrue(warm.status(),warm.status().contains("full=1"));
            }
            cache.drain();
            assertEquals(4,cache.published.size());
        }
    }

    private static void awaitState(Prewarm job,String part) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        while (!job.status().contains(part) && System.nanoTime()<deadline) Thread.sleep(10);
        assertTrue(job.status(),job.status().contains(part));
    }

    private byte[] regionColumns(int... xs) throws IOException {
        var buf=ByteBuffer.allocate((2+xs.length)*4096);
        for (int i=0;i<xs.length;i++) {
            int sector=i+2;
            buf.putInt(xs[i]*4,(sector<<8)|1);
            byte[] bytes=compressedNbt(2,nbt(xs[i],0,"full"));
            buf.position(sector*4096).putInt(1+bytes.length).put((byte)2).put(bytes);
        }
        return buf.array();
    }

    private interface WriterHook {
        void beforeTask(int task) throws IOException;
    }

    private static ExecutorService prewarmWriter(WriterHook hook) {
        return new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new LinkedBlockingQueue<>()) {
            private int tasks;
            @Override protected <T> RunnableFuture<T> newTaskFor(Callable<T> callable) {
                return super.newTaskFor(()->{
                    hook.beforeTask(++tasks);
                    return callable.call();
                });
            }
        };
    }

    private void assertStoredColumns(int... xs) throws IOException {
        var snapshots=new ArrayList<Pyramid.Snapshot>();
        try (var file=new Anvil(root,0,0)) {
            for (int x:xs) snapshots.addAll(context.parse(file.read(x,0)));
        }
        var expected=new Pyramid().apply(snapshots).changed();
        try (var db=open()) {
            var table=db.tables.get(ID);
            var index=new HashMap<SectionKey,LodStore.Meta>();
            table.drain(index::put);
            assertEquals(expected.keySet(),index.keySet());
            expected.forEach((key,blob)->assertArrayEquals(blob.wire(),table.restore(key).wire()));
        }
    }

    @Test public void prewarmReopensChangedRegionAndKeepsCommittedSlots() throws Exception {
        Path file=Files.write(root.resolve("r.0.0.mca"),regionColumns(0,1));
        // Move slot 1 to a new sector and put slot 2 at its old location.
        byte[] updated=regionColumns(0,2,1);
        config.prewarmOnlineChunksPerSec=4;
        try (var db=open(); var writer=prewarmWriter(task->{
            // Checkpoint lookup, then a live lookup and a commit for each one-column batch.
            if (task==5) Files.write(file,updated);
        })) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.players=1;
                warm.start(Prewarm.Scope.configured(config));
                awaitState(warm,"prewarm=DONE");
                String status=warm.status();
                assertTrue(status,status.contains("regions=1/1"));
                assertTrue(status,status.contains("scanned=4 full=3 "));
                assertTrue(status,status.contains("bad=0 changedFiles=1 "));
            }
        }
        try (var db=open()) {
            var latest=new Prewarm.Region(0,0,Files.getLastModifiedTime(file).toMillis(),Files.size(file),0);
            assertEquals(1024,latest.resume(db.tables.get(ID).checkpoint(latest.key())).cardinality());
        }
        assertStoredColumns(0,1,2);
    }

    @Test public void parallelRegionRetryDiscardsPendingColumnsAndPreservesLiveFence() throws Exception {
        Path file=Files.write(root.resolve("r.0.0.mca"),regionColumns(0,1,2,3,4,5,6,7));
        var updated=regionColumns(0,1,2,3,5,4,6,7,8,9);
        var skipped=compressedNbt(2,nbt(4,0,"minecraft:structure_starts"));
        ByteBuffer.wrap(updated).position(7*4096).putInt(skipped.length+1).put((byte)2).put(skipped);
        config.prewarmIdleChunksPerSec=16; // four reads per batch
        var live=List.of(tile(9,0,Blocks.WATER,14));
        var simultaneous=new CountDownLatch(4);
        var threads=ConcurrentHashMap.<Thread>newKeySet();
        var permits=new ArrayList<Long>();
        try (var bg=OffthreadBench.workers(4);var db=open();var writer=prewarmWriter(task->{
            // checkpoint + 4 live probes + commit, then replace the file before commit #2.
            if (task==11) Files.write(file,updated);
        })) {
            var cache=new DimensionCache(task->{
                if (!Thread.currentThread().getName().equals("LOD prewarm")) {
                    bg.analysis.execute(task);
                    return;
                }
                permits.add(System.nanoTime());
                bg.analysis.execute(()->{
                    threads.add(Thread.currentThread());
                    simultaneous.countDown();
                    try { simultaneous.await(2,TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    task.run();
                });
            });
            cache.attach(db,ID,context);
            cache.apply(Map.of(ChunkPos.asLong(9,0),live),true);
            cache.loaded.add(ChunkPos.asLong(8,0));
            long start=System.nanoTime();
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.start(Prewarm.Scope.configured(config));
                awaitState(warm,"prewarm=DONE");
                var status=warm.status();
                assertTrue(status,status.contains("scanned=12 full=7 skippedNotFull=1 structureStarts=1"));
                assertTrue(status,status.contains("skippedLive=2 bad=0 changedFiles=1"));
            }
            assertEquals(4,threads.size());
            assertEquals(12,permits.size());
            assertTrue(permits.getLast()-start>=TimeUnit.MICROSECONDS.toNanos(687500));
        }
        try (var db=open();var region=new Anvil(root,0,0)) {
            var t=db.tables.get(ID);
            var latest=new Prewarm.Region(0,0,Files.getLastModifiedTime(file).toMillis(),Files.size(file),0);
            var mask=latest.resume(t.checkpoint(0));
            assertEquals(1023,mask.cardinality());
            assertFalse(mask.get(8));
            assertTrue(t.live(ChunkPos.asLong(9,0)));
            var all=new ArrayList<>(live);
            for (int x:new int[]{0,1,2,3,5,6,7}) all.addAll(context.parse(region.read(x,0)));
            var expected=new Pyramid().apply(all).changed();
            var actual=new HashMap<SectionKey,LodStore.Meta>();
            t.drain(actual::put);
            assertEquals(expected.keySet(),actual.keySet());
            expected.forEach((k,b)->assertArrayEquals(b.wire(),t.restore(k).wire()));
        }
    }

    @Test public void prewarmStopsRetryingContinuouslyChangedRegion() throws Exception {
        Path file=Files.write(root.resolve("r.0.0.mca"),regionColumns(0,1));
        long time=Files.getLastModifiedTime(file).toMillis();
        var original=new Prewarm.Region(0,0,time,Files.size(file),0);
        config.prewarmOnlineChunksPerSec=4;
        try (var db=open(); var writer=prewarmWriter(task->{
            // The first commit succeeds. Every attempted commit of slot 1 sees a new mtime.
            if (task>=5 && task%2==1) Files.setLastModifiedTime(file,FileTime.fromMillis(time+2000L*task));
        })) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.players=1;
                warm.start(Prewarm.Scope.configured(config));
                awaitState(warm,"prewarm=DONE");
                String status=warm.status();
                assertTrue(status,status.contains("regions=1/1"));
                assertTrue(status,status.contains("scanned=10 full=1 "));
                assertTrue(status,status.contains("bad=0 changedFiles=9 "));
            }
        }
        try (var db=open()) {
            var checkpoint=db.tables.get(ID).checkpoint(original.key());
            assertEquals(BitSet.valueOf(new long[]{1}),original.resume(checkpoint));
            var latest=new Prewarm.Region(0,0,Files.getLastModifiedTime(file).toMillis(),Files.size(file),0);
            assertTrue(latest.resume(checkpoint).isEmpty());
        }
        assertStoredColumns(0);
    }

    @Test public void realWorkerYieldsAndResumesPartialMaskAfterCancel() throws Exception {
        var path=region(0,0,2,false,nbt(0,0,"full"));
        byte[] first=Files.readAllBytes(path);
        byte[] second=Files.readAllBytes(region(1,0,2,false,nbt(1,0,"minecraft:structure_starts")));
        var buf=ByteBuffer.allocate(16384).put(first).put(second,8192,4096);
        buf.putInt(4,769);
        Files.write(path,buf.array());
        config.prewarmIdleChunksPerSec=1;
        config.persistCommitBatch=1;
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.mspt=60;
                warm.start(Prewarm.Scope.configured(config));
                awaitState(warm,"YIELDING_LOAD");
                warm.command("pause");
                warm.mspt=0;
                awaitState(warm,"PAUSED");
                assertTrue(warm.status().contains("scanned=0"));
                warm.command("resume");
                awaitState(warm,"full=1");
                warm.command("cancel");
                awaitState(warm,"IDLE");
            }
            cache.drain();
            assertEquals(4,cache.published.size());
        }
        config.prewarmIdleChunksPerSec=64;
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var warm=new Prewarm(root,context,cache,db,writer,config)) {
                warm.start(Prewarm.Scope.configured(config));
                awaitState(warm,"DONE");
                assertTrue(warm.status(),warm.status().contains("scanned=1 full=0 skippedNotFull=1 structureStarts=1"));
            }
            cache.drain();
            for (var entry:cache.published.entrySet()) {
                var k=entry.getKey();
                var blob=cache.table.restore(k);
                var d=SectionCodec.decode(entry.getValue().hash(),blob.wire());
                assertTrue(d.known().get(k.patchStart(0,0,0)));
                assertFalse(d.known().get(k.patchStart(1,0,0)));
            }
        }
    }

    @Test public void uncommittedH2EditsCannotPublishDanglingIndex() throws Exception {
        var initial=new Pyramid().apply(List.of(tile(0,0,Blocks.GRANITE,7))).changed();
        try (var db=open()) {
            db.tables.get(ID).stage(initial,Map.of(),false);
            db.flush();
        }
        var mv=new MVStore.Builder().fileName(path.toString()).autoCommitDisabled().open();
        try {
            mv.openMap("blobs/"+ID).clear();
            mv.openMap("prewarm_state/"+ID).put(0L,new byte[144]);
        } finally { mv.closeImmediately(); }
        try (var db=open()) {
            var table=db.tables.get(ID);
            assertNull(table.checkpoint(0L));
            var index=new HashMap<SectionKey,LodStore.Meta>();
            table.drain(index::put);
            assertEquals(4,index.size());
            for (var k:index.keySet())
                assertArrayEquals(initial.get(k).wire(),table.restore(k).wire());
        }
    }

    private static void sample(Prewarm job,String part) throws InterruptedException {
        awaitState(job,part);
        System.out.println("M4 fixture "+java.time.Instant.now()+" "+job.status());
    }

    @Test public void followAcrossRegionAndYieldToLiveAndBothDiskGuards() throws Exception {
        config.prewarmOnlineChunksPerSec=3;
        config.playerFollowRegionRadius=1;
        config.playerFollowMaxRegionsPerPlayer=1;
        config.persistCommitBatch=1;
        region(-32,0,2,false,nbt(-32,0,"full"));
        region(0,0,2,false,nbt(0,0,"full"));
        region(32,0,2,false,nbt(32,0,"full"));
        region(64,0,2,false,nbt(64,0,"full"));
        var first=List.of(new Prewarm.Player("LodTestBot",-256,256));
        var moved=List.of(new Prewarm.Player("LodTestBot",256,256));
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var job=new Prewarm(root,context,cache,db,writer,config)) {
                job.players=1;
                job.mspt=45;
                job.follow(first);
                sample(job,"YIELDING_LOAD");
                assertTrue(job.status().contains("follow=true targets=[LodTestBot@-1,0]"));
                assertTrue(job.status().contains("scanned=0"));
                job.mspt=1;
                sample(job,"prewarm=DONE");
                assertTrue(job.status().contains("region=-1,0 regions=1/1"));
                job.pending=200;
                job.follow(moved);
                sample(job,"YIELDING_LOAD");
                assertTrue(job.status().contains("targets=[LodTestBot@0,0]"));
                config.maxStoreBytes=1;
                job.pending=0;
                sample(job,"DISK_GUARD");
                config.minFreeDiskBytes=Long.MAX_VALUE;
                config.maxStoreBytes=1L<<30;
                Thread.sleep(200);
                sample(job,"DISK_GUARD");
                assertTrue(job.status().contains("scanned=0"));
                config.minFreeDiskBytes=0;
                sample(job,"prewarm=DONE");
                assertTrue(job.status(),job.status().contains("region=0,0 regions=1/1 unchanged=1 scanned=1 full=1"));
                job.command("pause");
                job.follow(first);
                assertTrue(job.status().contains("targets=[LodTestBot@0,0]"));
                job.command("resume");
                job.follow(first);
                sample(job,"prewarm=DONE");
                assertTrue(job.status().contains("regions=0/0 unchanged=2 scanned=0"));
                job.follow(List.of());
                assertTrue(job.status().contains("prewarm=IDLE follow=false"));
                job.command("cancel");
                job.follow(moved);
                assertTrue(job.status().contains("followEnabled=false"));
            }
        }
    }

    @Test public void followSkipsLoadedDurableLiveAndDoneBeforeReading() throws Exception {
        config.prewarmOnlineChunksPerSec=3;
        config.playerFollowRegionRadius=2;
        config.prewarmMaxRegions=3;
        for (int x:new int[]{-64,-32,0,32,64}) region(x,0,2,false,nbt(x,0,"full"));
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            cache.loaded.add(ChunkPos.asLong(0,0));
            cache.apply(Map.of(ChunkPos.asLong(-32,0),List.of(tile(-32,0,Blocks.WATER,5))),true);
            db.flush();
            var done=root.resolve("r.1.0.mca");
            var r=new Prewarm.Region(1,0,Files.getLastModifiedTime(done).toMillis(),Files.size(done),0);
            BitSet mask=new BitSet();
            mask.set(0,1024);
            cache.table.checkpoint(r.key(),r.checkpoint(mask));
            db.flush();
            try (var job=new Prewarm(root,context,cache,db,writer,config)) {
                job.players=1;
                job.follow(List.of(new Prewarm.Player("LodTestBot",254,256)));
                sample(job,"prewarm=DONE");
                assertTrue(job.status(),job.status().contains("region=-2,0 regions=3/3 unchanged=1 scanned=1 full=1"));
                assertTrue(job.status().contains("skippedLive=2 bad=0"));
                assertTrue(job.status().contains("cap=3"));
                assertFalse(BitSet.valueOf(ByteBuffer.wrap(cache.table.checkpoint(0L),16,128)).get(0));
                assertNull(cache.table.checkpoint(ChunkPos.asLong(2,0)));
            }
        }
    }

    @Test public void followRetargetPreservesPartialMaskAndThrottle() throws Exception {
        config.playerFollowRegionRadius=0;
        config.prewarmOnlineChunksPerSec=2;
        config.persistCommitBatch=1;
        Path file=region(0,0,2,false,nbt(0,0,"full"));
        byte[] one=Files.readAllBytes(file);
        byte[] two=Files.readAllBytes(region(1,0,2,false,nbt(1,0,"full")));
        Files.write(file,ByteBuffer.allocate(16384).put(one).put(two,8192,4096).putInt(4,769).array());
        region(32,0,2,false,nbt(32,0,"full"));
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var job=new Prewarm(root,context,cache,db,writer,config)) {
                job.players=1;
                var here=List.of(new Prewarm.Player("LodTestBot",32,32));
                long start=System.nanoTime();
                job.follow(here);
                sample(job,"full=1");
                job.pending=1;
                sample(job,"YIELDING_LOAD");
                job.follow(List.of(new Prewarm.Player("LodTestBot",543,32)));
                sample(job,"YIELDING_LOAD");
                job.pending=0;
                sample(job,"prewarm=DONE");
                assertTrue(job.status().contains("region=1,0"));
                job.follow(here);
                sample(job,"prewarm=DONE");
                assertTrue(job.status().contains("scanned=1 full=1"));
                assertTrue(System.nanoTime()-start>=TimeUnit.MILLISECONDS.toNanos(995));
                assertEquals(1024,BitSet.valueOf(ByteBuffer.wrap(cache.table.checkpoint(0L),16,128)).cardinality());
            }
        }
    }

    @Test public void projectedSiblingBecomesExposedAfterReopen() throws Exception {
        verifyExposedSibling(0); // Pure shell permanently replaces the buried light before projection.
        config.surfaceProfile="conservative";
        config.surfaceDepth=16;
        verifyExposedSibling(0xbd);
    }

    private void verifyExposedSibling(int expectedLight) throws Exception {
        path=root.resolve(LodStore.fileName(config));
        var random=new Random(22);
        var materials=List.of(Blocks.STONE,Blocks.DIORITE,Blocks.GRANITE,Blocks.ANDESITE);
        var original=new ArrayList<Pyramid.Snapshot>();
        for (int x=0;x<4;x++) for (int z=0;z<4;z++) for (int y=0;y<4;y++) {
            var section=new LevelChunkSection(context.factory());
            for (int i=0;i<4096;i++)
                section.setBlockState(i&15,i>>8,i>>4&15,materials.get(random.nextInt(4)).defaultBlockState());
            original.add(new Pyramid.Snapshot(SectionPos.of(x,y,z),section,new DataLayer(11),new DataLayer(13)));
        }
        var k=SectionKey.at(2,0,0,0);
        var reference=new Pyramid(null,config.hotGridLimit,true,config);
        var first=reference.apply(original).changed().get(k);
        int index=SectionKey.index(3,2,2);
        var expected=SectionCodec.decode(first.hash(),first.wire());
        var view=FarView.project(first,3);
        assertNotEquals(first.hash(),view.hash());
        var inside=SectionCodec.decode(view.hash(),view.wire());
        assertTrue(FarView.opaque(inside.palette()[inside.indices()[index]]));
        assertEquals(0,inside.light()[index]);
        try (var db=open()) {
            var t=db.tables.get(ID);
            t.stage(new Pyramid(t,1,true,config).apply(original).changed(),Map.of(),false);
        }
        var remove=List.of(new Pyramid.Snapshot(SectionPos.of(1,0,0),new LevelChunkSection(context.factory()),null,new DataLayer(15)));
        try (var db=open()) {
            var t=db.tables.get(ID);
            var update=new Pyramid(t,1,true,config).apply(remove).changed();
            t.stage(update,Map.of(),true);
            db.flush();
            assertArrayEquals(reference.apply(remove).changed().get(k).wire(),t.restore(k).wire());
            var after=FarView.project(t.restore(k),3);
            var d=SectionCodec.decode(after.hash(),after.wire());
            assertEquals(expected.palette()[expected.indices()[index]],d.palette()[d.indices()[index]]);
            assertEquals(expectedLight,d.light()[index]&255);
        }
    }

    @Test public void followDirectionAndOverlappingPlayers() throws Exception {
        config.playerFollowRegionRadius=1;
        config.playerFollowMaxRegionsPerPlayer=1;
        config.prewarmMaxRegions=2;
        region(-32,0,2,false,nbt(-32,0,"full"));
        region(32,0,2,false,nbt(32,0,"full"));
        region(64,0,2,false,nbt(64,0,"full"));
        try (var db=open(); var writer=Executors.newSingleThreadExecutor()) {
            var cache=new DimensionCache();
            cache.attach(db,ID,context);
            try (var job=new Prewarm(root,context,cache,db,writer,config)) {
                job.players=1;
                job.pending=3;
                job.follow(List.of(new Prewarm.Player("A",-256,256)));
                sample(job,"YIELDING_LOAD");
                var east=new Prewarm.Player("A",256,256);
                job.follow(List.of(east));
                job.pending=0;
                sample(job,"prewarm=DONE");
                assertTrue(job.status(),job.status().contains("region=1,0 regions=1/1"));
                job.players=2;
                job.follow(List.of(east,new Prewarm.Player("B",768,256)));
                sample(job,"prewarm=DONE");
                assertTrue(job.status(),job.status().contains("regions=2/2 unchanged=1 scanned=2 full=2"));
                assertTrue(job.status().contains("targets=[A@0,0, B@1,0]"));
            }
        }
    }
}
