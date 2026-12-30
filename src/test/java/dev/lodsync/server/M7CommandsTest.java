package dev.lodsync.server;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.lodsync.*;
import dev.lodsync.core.*;
import net.minecraft.commands.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import static org.junit.Assert.*;

public class M7CommandsTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private static final String NETHER="minecraft:the_nether",END="minecraft:the_end";
    private Path root,path;
    private ConfigManager manager;
    @BeforeClass public static void bootstrap() { if (M3Test.context==null) M3Test.setup(); }
    @Before public void setup() throws Exception {
        root=temp.getRoot().toPath();
        path=root.resolve("config/voxystream.json");
        SyncConfig.init(path);
        manager=SyncConfig.manager();
        manager.set("minFreeDiskBytes","0");
    }
    @After public void cleanup() {
        SyncMod.selection=null;
        SyncConfig.init(root.resolve("defaults.json"));
    }
    private static void fields(String status,String names) {
        for (var key:names.split(" ")) assertTrue(key+" in "+status,status.contains(key+"="));
    }
    @Test public void radiusAndRegionGeometry() throws Exception {
        for (var n:List.of("4096","256c","8r")) assertEquals(4096,Selection.parseRadius(n));
        for (var n:List.of("15","0c","1.5","-1","16b","131073","8193c","257r","9999999999999999999r"))
            assertThrows(IllegalArgumentException.class,()->Selection.parseRadius(n));
        assertEquals(16,Selection.parseRadius("1c"));
        assertEquals(131072,Selection.parseRadius("256r"));
        var sel=new Selection(SyncConfig.get());
        sel.x=-1;
        sel.z=-17;
        sel.blocks=80;
        assertTrue(sel.scope().contains(4,3));
        assertFalse(sel.scope().contains(5,3));
        sel.shape=Selection.Shape.circle;
        assertTrue(sel.scope().contains(2,2)); // 3,4 from (-1,-2)
        assertFalse(sel.scope().contains(3,2));
        sel.blocks=79;
        assertFalse(sel.scope().contains(2,2));
        sel.x=sel.z=0;
        sel.blocks=512;
        for (int x=-2;x<=2;x++) for (int z=-2;z<=2;z++) {
            var scope=sel.scope();
            boolean any=false;
            for (int i=0;i<1024;i++) any|=scope.contains(32*x+i%32,32*z+i/32);
            assertEquals(any,scope.intersects(x,z));
        }
        assertTrue(sel.scope().intersects(1,0));
        assertFalse(sel.scope().intersects(1,-1));
        Files.createFile(root.resolve("r.1.0.mca"));
        Files.createFile(root.resolve("r.1.-1.mca"));
        Files.createDirectory(root.resolve("r.0.0.mca"));
        assertEquals(1,(int)sel.preview(root).get(3,TimeUnit.SECONDS));
        sel.shape=Selection.Shape.square;
        assertEquals(2,(int)sel.preview(root).get(3,TimeUnit.SECONDS));
        assertEquals(0,(int)sel.preview(root.resolve("empty")).get(3,TimeUnit.SECONDS));
        assertFalse(Files.exists(root.resolve("empty")));
    }

    @Test public void configRoundTripValidationAndStartupIsolation() throws Exception {
        var fields=Arrays.stream(SyncConfig.class.getFields()).map(java.lang.reflect.Field::getName).collect(Collectors.toSet());
        assertEquals(fields,ConfigManager.options().keySet());
        assertEquals(13,ConfigManager.options().values().stream().filter(o->!o.hot()).count());
        assertEquals(path,manager.path());
        assertTrue(manager.list("SuRfAcE").contains("[restart] surfaceDepth=6"));
        assertFalse(manager.list("surface").contains("prewarm"));
        var pyramid=new Pyramid();
        var cfg=SyncConfig.get();
        try (var pools=new Background(cfg);var db=new LodStore(root.resolve(LodStore.fileName(cfg)),cfg,List.of())) {
            assertTrue(manager.set("surfaceDepth","32").contains("[restart required]"));
            manager.set("surfaceMode","false");
            manager.set("surfaceProfile","conservative");
            manager.set("analysisWorkers","11");
            manager.set("normalizeVisualPalette","false");
            assertTrue(manager.get("surfaceDepth").contains("32 effective=6 default=6"));
            assertEquals(cfg.analysisWorkers,pools.analysis.getCorePoolSize());
            manager.set("prewarmMaxMspt","38.5");
            assertEquals(38.5,SyncConfig.get().prewarmMaxMspt,0);
            assertEquals(6,SyncConfig.get().surfaceDepth);
            assertTrue(db.info().contains("sampling=pureshell6-visual"));
            assertTrue(Files.readString(path).contains("\"surfaceDepth\": 32"));
            assertTrue(manager.reload().contains("surfaceDepth"));
            for (var py:List.of(pyramid,new Pyramid())) {
                var b=py.apply(PyramidTest.cliff(0,63)).changed().get(new SectionKey(1,0,0,0));
                var d=SectionCodec.decode(b.hash(),b.wire());
                assertEquals("minecraft:stone[]|minecraft:plains",d.palette()[d.indices()[SectionKey.index(7,10,0)]]);
            }
            assertEquals("lod_v2-pureshell6-visual.mv",LodStore.fileName(SyncConfig.get()));
        }
        manager.reset("prewarmMaxMspt");
        assertEquals(25,SyncConfig.get().prewarmMaxMspt,0);
        Files.writeString(path,Files.readString(path).replace("\"minRingAnchor\": 8","\"minRingAnchor\": 17"));
        String report=manager.reload();
        assertTrue(report,report.contains("minRingAnchor") && report.contains("[restart required]"));
        assertEquals(17,SyncConfig.get().minRingAnchor);
        SyncConfig.init(path);
        assertEquals(32,SyncConfig.get().surfaceDepth);
        assertFalse(SyncConfig.get().surfaceMode);
        assertEquals(11,SyncConfig.get().analysisWorkers);
        assertEquals(17,SyncConfig.get().minRingAnchor);
    }

    @Test public void invalidEditsAndFailedMoveAreTransactional() throws Exception {
        String original=Files.readString(path);
        for (String pair:List.of("surfaceDepth 3","prewarmOrder none","autoPrewarmEnabled yes","surfaceMode 1",
                "prewarmDimension ../bad","bytesPerSecond 1.5","maxStoreBytes 1099511627777","prewarmMaxMspt NaN",
                "prewarmMaxMspt 101","prewarmOnlineChunksPerSec 33","minFreeDiskBytes -1","unknown true")) {
            var parts=pair.split(" ");
            assertThrows(pair,IllegalArgumentException.class,()->manager.set(parts[0],parts[1]));
        }
        assertEquals(original,Files.readString(path));
        var live=SyncConfig.get();
        for (var json:List.of("{","null","{\"surfaceMode\":\"true\"}","{\"minRingAnchor\":-1}","{\"surfaceProfile\":null}")) {
            Files.writeString(path,json);
            assertThrows(RuntimeException.class,manager::reload);
            assertSame(live,SyncConfig.get());
        }
        Files.delete(path);
        Files.createDirectory(path);
        Files.writeString(path.resolve("sentinel"),original);
        assertThrows(IOException.class,()->manager.set("minRingAnchor","9"));
        assertSame(live,SyncConfig.get());
        assertEquals(original,Files.readString(path.resolve("sentinel")));
        try (var entries=Files.list(path.getParent())) { assertEquals(List.of(path),entries.toList()); }
    }

    private static void await(Prewarm job,String wanted) throws InterruptedException {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while (!job.status().contains(wanted) && System.nanoTime()<end) Thread.sleep(10);
        assertTrue(job.status(),job.status().contains(wanted));
    }
    private Prewarm.Target target(LodStore db,String id) throws IOException {
        var cache=new DimensionCache();
        cache.attach(db,id,M3Test.context);
        return new Prewarm.Target(Files.createDirectories(root.resolve(id).resolve("region")),M3Test.context,cache);
    }
    @Test public void singleProducerAcrossDimensionsLimitsAndReporting() throws Exception {
        manager.set("prewarmMaxRegions","1");
        var cfg=SyncConfig.get();
        var dims=List.of(new LodStore.Dimension(NETHER,0,64),new LodStore.Dimension(END,0,64));
        try (var db=new LodStore(root.resolve(LodStore.fileName(cfg)),cfg,dims);var writer=Executors.newSingleThreadExecutor()) {
            var nether=target(db,NETHER);
            var end=target(db,END);
            for (var name:List.of("r.0.0.mca","r.1.0.mca","r.1.1.mca"))
                Files.write(nether.dir().resolve(name),new byte[8192]);
            Files.write(end.dir().resolve("r.0.0.mca"),new byte[8192]);
            try (var job=new Prewarm(Map.of(NETHER,nether,END,end),db,writer,cfg)) {
                var scope=new Prewarm.Scope(0,0,512,true,Selection.Shape.circle);
                job.mspt=90;
                assertEquals(2,(int)job.start(NETHER,scope).get(3,TimeUnit.SECONDS));
                await(job,"YIELDING_LOAD");
                job.command("pause");
                await(job,"PAUSED");
                manager.set("prewarmIdleChunksPerSec","99");
                assertTrue(job.status().contains("cap=99"));
                assertTrue(job.progress().contains("PAUSED dimension="+NETHER));
                assertTrue(job.due(System.nanoTime()+TimeUnit.SECONDS.toNanos(16)));
                job.quiet(0);
                assertFalse(job.due(Long.MAX_VALUE));
                job.quiet(5);
                assertTrue(job.toggleSilent().contains("silent=true"));
                assertFalse(job.due(Long.MAX_VALUE));
                job.toggleSilent();
                assertTrue(job.due(Long.MAX_VALUE));
                job.mspt=0;
                job.command("resume");
                await(job,"DONE");
                assertTrue(job.progress(),job.progress().contains("100.00% regions 2/2"));
                assertTrue(job.progress().contains("ETA 0s"));
                fields(job.status(),"prewarm follow targets region regions unchanged scanned full skippedNotFull structureStarts skippedOldVersion future skippedLive bad changedFiles yields cap cps followEnabled paused livePending");
                var table=db.tables.get(NETHER);
                var mask=BitSet.valueOf(Arrays.copyOfRange(table.checkpoint(0),16,144));
                assertTrue(mask.get(31));
                assertFalse(mask.get(31*32+31));
                assertNull(db.tables.get(END).checkpoint(0));
                job.mspt=90;
                job.start(END,scope);
                await(job,"YIELDING_LOAD");
                assertTrue(job.progress().contains(END));
                job.command("cancel");
                await(job,"IDLE");
                job.mspt=0;
                job.start(END,scope);
                await(job,"DONE");
                assertNotNull(db.tables.get(END).checkpoint(0));
                var before=SyncConfig.get();
                manager.set("prewarmDimension",NETHER);
                manager.set("autoPrewarmEnabled","true");
                job.reconfigure(before);
                await(job,"regions=1/1");
                assertTrue(job.progress().contains(NETHER));
                before=SyncConfig.get();
                manager.set("prewarmDimension",END);
                job.reconfigure(before);
                await(job,"regions=1/1");
                assertTrue(job.progress().contains(END));
            }
        }
    }

    @Test public void legacyBudgetAndManualPriorityOverAutomaticAndFollow() throws Exception {
        manager.set("prewarmMaxRegions","1");
        manager.set("prewarmDimension",NETHER);
        manager.set("autoPrewarmEnabled","true");
        var cfg=SyncConfig.get();
        var dims=List.of(new LodStore.Dimension(NETHER,0,64),new LodStore.Dimension(END,0,64));
        try (var db=new LodStore(root.resolve(LodStore.fileName(cfg)),cfg,dims);var writer=Executors.newSingleThreadExecutor()) {
            var nether=target(db,NETHER);
            var end=target(db,END);
            for (var name:List.of("r.0.0.mca","r.1.0.mca")) Files.write(nether.dir().resolve(name),new byte[8192]);
            var area=new Prewarm.Scope(0,0,64,true);
            try (var job=new Prewarm(Map.of(NETHER,nether,END,end),db,writer,cfg)) {
                job.start(area);
                await(job,"DONE");
                assertTrue(job.status(),job.status().contains("regions=1/1"));
                job.mspt=70;
                job.automatic();
                await(job,"YIELDING_LOAD");
                job.start(END,area);
                job.follow(List.of(new Prewarm.Player("Alex",0,0)));
                await(job,"YIELDING_LOAD");
                assertTrue(job.progress().contains(END));
                job.mspt=0;
                await(job,"DONE");
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while (job.progress().contains(END) && System.nanoTime()<deadline) {
                    job.follow(List.of());
                    Thread.sleep(10);
                }
                assertTrue(job.progress(),job.progress().contains(NETHER));
                await(job,"DONE");
                job.mspt=70;
                job.follow(List.of(new Prewarm.Player("Alex",0,0)));
                await(job,"YIELDING_LOAD");
                assertTrue(job.status().contains("follow=true"));
                var before=SyncConfig.get();
                manager.set("playerFollowPrewarmEnabled","false");
                job.reconfigure(before);
                assertTrue(job.status().contains("follow=false"));
                assertTrue(job.status().contains("followEnabled=false"));
            }
        }
    }

    @Test public void diskGuardRecoveryProjectionAndRawStatus() throws Exception {
        var c=SyncConfig.get();
        try (var db=new LodStore(root.resolve(LodStore.fileName(c)),c,List.of(new LodStore.Dimension(END,0,64)))) {
            var t=db.tables.get(END);
            var blob=M4Test.noisyRock();
            var key=new SectionKey(4,0,0,0);
            var index=new HashMap<SectionKey,LodStore.Meta>();
            t.stage(Map.of(key,blob),Map.of(),true);
            manager.set("minFreeDiskBytes",Long.toString(Long.MAX_VALUE));
            db.flush();
            assertFalse(db.writable());
            assertTrue(db.info().contains("diskGuard=true"));
            manager.set("minFreeDiskBytes","0");
            db.maintain(System.nanoTime(),true);
            assertTrue(db.writable());
            t.drain(index::put);
            assertNotEquals(blob.hash(),index.get(key).hash());
            manager.set("cullFarInterior","false");
            manager.set("simplifyFarLight","false");
            db.refresh();
            t.drain(index::put);
            assertEquals(blob.hash(),index.get(key).hash());
            assertTrue(index.get(key).live());
            manager.set("maxStoreBytes","0");
            db.maintain(System.nanoTime(),true);
            assertFalse(db.writable());
            manager.reset("maxStoreBytes");
            db.maintain(System.nanoTime(),true);
            assertTrue(db.writable());
            manager.set("persistCommitBatch","1");
            t.checkpoint(2,new byte[144]);
            db.maybeFlush();
            assertTrue(db.info(),db.info().contains("commits=3"));
            manager.set("persistCommitBatch","100");
            manager.set("persistFlushSeconds","1");
            t.checkpoint(3,new byte[144]);
            db.maintain(System.nanoTime()+TimeUnit.SECONDS.toNanos(2),false);
            assertTrue(db.info().contains("commits=4"));
            fields(db.info(),"persistence sampling db bytes free commits hotBlob refreshPending readsPending failed diskGuard maxStoreBytes minFreeDiskBytes compactStoreOnStartup");
        }
        fields(SyncMod.status(END,new DimensionCache()),"dimension planWorkers analysisWorkers readWorkers cullFarInterior simplifyFarLight liveCapture L0..4 pending busy errors hotGrid liveCols coldReads dirtyToMipP95ms subscribers active onlineBytes totalBytes compressedBytesOnline bodies prewarmBodies manifestBytes mspt prewarm");
        assertTrue(SyncMod.players().contains("No active"));
    }

    @Test public void activeSubscriptionReplansRingsAndRenegotiatesRadius() throws Exception {
        var cache=new DimensionCache();
        var rootKey=new SectionKey(4,3,0,0); // near edge at 96 chunks
        var child=rootKey.child(0);
        cache.roots.add(rootKey);
        for (var k:List.of(rootKey,child)) cache.published.put(k,new LodStore.Meta(UUID.randomUUID(),1,0,false,0,99));
        var packets=new ArrayList<Packet>();
        try (var bg=OffthreadBench.workers(1)) {
            var sub=new Subscription(null,OffthreadBench.HELLO,4,bg.plans,packets::add);
            sub.tick(0,0,0,0,cache);
            bg.plans.submit(()->{}).get();
            sub.tick(0,0,0,1,cache);
            assertEquals(Set.of(rootKey),sub.desired().keySet());
            manager.set("minRingAnchor","16");
            sub.tick(0,0,0,2,cache);
            bg.plans.submit(()->{}).get();
            sub.tick(0,0,0,3,cache);
            assertTrue(sub.desired().containsKey(child));
            manager.set("maxStreamRadius","32");
            sub.tick(0,0,0,4,cache);
            bg.plans.submit(()->{}).get();
            sub.tick(0,0,0,5,cache);
            assertTrue(sub.desired().isEmpty());
            assertEquals(32,sub.radius);
            assertTrue(packets.stream().anyMatch(p->p.kind()==Packet.Kind.SERVER_SETTINGS && p.radius()==32 && p.session()==sub.session));
            assertTrue(packets.stream().anyMatch(p->p.kind()==Packet.Kind.WITHDRAW));
            fields(sub.status("Alex"),"dimension radius vanilla frames compressedBytes queued");
            manager.set("burstBytes","131072");
            long now=System.nanoTime();
            assertEquals(131072,sub.refill(now));
            manager.set("burstBytes","1048576");
            manager.set("bytesPerSecond","16384");
            assertEquals(147456,sub.refill(now+1_000_000_000L));
            manager.set("bytesPerSecond","32768");
            assertEquals(180224,sub.refill(now+2_000_000_000L));
            sub.close();
        }
    }

    @Test public void policyChangesWhilePlanIsQueuedRejectOldResult() throws Exception {
        var cache=new DimensionCache();
        var key=new SectionKey(4,3,0,0);
        cache.roots.add(key);
        cache.published.put(key,new LodStore.Meta(UUID.randomUUID(),1,0,false,0,99));
        var packets=new ArrayList<Packet>();
        try (var bg=OffthreadBench.workers(1)) {
            var latch=new CountDownLatch(1);
            bg.plans.submit(()->latch.await(3,TimeUnit.SECONDS));
            var sub=new Subscription(null,OffthreadBench.HELLO,4,bg.plans,packets::add);
            sub.tick(0,0,0,0,cache);
            manager.set("maxStreamRadius","16");
            sub.tick(0,0,0,1,cache);
            latch.countDown();
            for (int tick=2;tick<=4;tick++) {
                bg.plans.submit(()->{}).get();
                sub.tick(0,0,0,tick,cache);
            }
            assertTrue(sub.desired().isEmpty());
            assertFalse(packets.stream().anyMatch(p->p.kind()==Packet.Kind.MANIFEST));
            sub.close();
        }
    }

    @Test public void commandTreePermissionsCompletionsAndConsole() throws Exception {
        var dispatcher=new CommandDispatcher<CommandSourceStack>();
        AdminCommands.register(dispatcher);
        SyncMod.selection=new Selection(SyncConfig.get());
        var log=new ArrayList<String>();
        var source=new CommandSource() {
            public boolean acceptsFailure() { return true; }
            public boolean acceptsSuccess() { return true; }
            public boolean shouldInformAdmins() { return false; }
            public void sendSystemMessage(Component msg) { log.add(msg.getString()); }
        };
        var op=new CommandSourceStack(source,Vec3.ZERO,Vec2.ZERO,null,PermissionSet.ALL_PERMISSIONS,"console",Component.empty(),null,null);
        var rootNode=dispatcher.getRoot().getChild("voxylod");
        assertTrue(rootNode.canUse(op));
        assertFalse(rootNode.canUse(op.withPermission(PermissionSet.NO_PERMISSIONS)));
        for (var cmd:List.of("status raw","prewarm start 0 -8 8192","prewarm start","pause","continue","resume","cancel","silent","quiet 0","world mod:custom","prewarm status","prewarm pause","prewarm resume","prewarm cancel","progress","selection","spawn","start","persist flush","persist info"))
            assertNotNull(cmd,dispatcher.parse("voxylod "+cmd,op).getContext().getCommand());
        for (var cmd:List.of("help","center -80 4096","shape circle","radius 256c","config list prewarm",
                "config set surfaceDepth 20","config get surfaceDepth","config reload","config reset surfaceDepth","persist compact-next-restart"))
            assertEquals(cmd,1,dispatcher.execute("voxylod "+cmd,op));
        assertTrue(SyncConfig.get().compactStoreOnStartup);
        assertTrue(log.stream().anyMatch(s->s.contains("effective=6")));
        assertEquals(0,dispatcher.execute("voxylod center",op));
        assertTrue(log.getLast().contains("<x> <z>"));
        assertEquals(0,dispatcher.execute("voxylod radius 0c",op));
        assertEquals(0,dispatcher.execute("voxylod config set zstdLevel 10",op));
        assertThrows(CommandSyntaxException.class,()->dispatcher.execute("voxylod quiet 3601",op));
        for (var pair:Map.of("radius ","8r","shape ","circle","config get prewarm","prewarmMaxRegions",
                "config set surfaceProfile ","pure_shell","config set surfaceMode ","false").entrySet()) {
            var suggestions=dispatcher.getCompletionSuggestions(dispatcher.parse("voxylod "+pair.getKey(),op)).get();
            assertTrue(suggestions.toString(),suggestions.getList().stream().anyMatch(s->s.getText().equals(pair.getValue())));
        }
    }
}
