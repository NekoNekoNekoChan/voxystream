package dev.lodsync.server;

import dev.lodsync.Packet;
import dev.lodsync.SyncConfig;
import net.minecraft.world.level.ChunkPos;
import dev.lodsync.core.*;
import dev.lodsync.core.SectionCodec.Blob;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;
import static dev.lodsync.server.OffthreadBench.*;

public class M6Test {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    @BeforeClass public static void bootstrap() {
        if (M3Test.context==null) M3Test.setup();
    }

    private static void fence(Background bg) throws Exception {
        bg.plans.submit(()->{}).get(5,TimeUnit.SECONDS);
    }

    @Test(timeout=10000) public void queuedMovesCoalesceAndOrderedPlanMatchesSync() throws Exception {
        var c=scene();
        var output=new ArrayList<Packet>();
        var main=Thread.currentThread();
        try (var bg=workers(4)) {
            var sub=new Subscription(null,HELLO,4,bg.plans,p->{ assertSame(main,Thread.currentThread()); return output.add(p); });
            var busy=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            var blocker=bg.plans.submit(()->{
                busy.countDown();
                assertTrue(release.await(5,TimeUnit.SECONDS));
                return Thread.currentThread();
            });
            try {
                assertTrue(busy.await(2,TimeUnit.SECONDS));
                for (int i=0;i<=100;i++) sub.tick(i-100,2,i*15, i,c);
                assertEquals(1,bg.plans.getQueue().size());
                assertTrue(sub.desired().isEmpty());
                assertEquals(1,output.size());
            } finally { release.countDown(); }
            assertNotSame(main,blocker.get());
            fence(bg);
            assertTrue(sub.desired().isEmpty());
            sub.tick(0,2,1500,101,c);
            var expected=StreamPlan.build(0,2,1500,100,4,512,8,12288,c.roots,c.published,new HashMap<>());
            assertEquals(expected,sub.desired());
            assertEquals(List.copyOf(expected.keySet()),List.copyOf(sub.desired().keySet()));
            for (int tick=102;tick<=200;tick++) {
                fence(bg);
                sub.tick(0,2,1500,tick,c);
            }
            var packets=output.stream().filter(p->p.kind()==Packet.Kind.MANIFEST).toList();
            assertTrue(packets.stream().allMatch(p->p.entries().size()<=Packet.BATCH));
            assertEquals(List.copyOf(expected.values()),packets.stream().flatMap(p->p.entries().stream()).toList());
            sub.close();
        }
    }

    @Test public void revisionFenceAndDisconnectDropLateResults() throws Exception {
        var c=scene();
        var output=new ArrayList<Packet>();
        try (var bg=workers(1)) {
            var sub=new Subscription(null,HELLO,4,bg.plans,output::add);
            sub.tick(0,0,0,0,c);
            fence(bg);
            c.revision++;
            sub.tick(0,0,0,1,c);
            assertTrue(sub.desired().isEmpty());
            fence(bg);
            sub.close();
            sub.tick(0,0,0,2,c);
            assertTrue(sub.desired().isEmpty());
            assertEquals(1,output.size());
            var release=new CountDownLatch(1);
            bg.plans.submit(()->release.await(2,TimeUnit.SECONDS));
            try {
                var queued=new Subscription(null,HELLO,4,bg.plans,output::add);
                queued.tick(0,0,0,1,c);
                queued.close();
                assertTrue(bg.plans.getQueue().stream().noneMatch(t->t instanceof Future<?> f && f.isCancelled()));
            } finally { release.countDown(); }
        }
    }

    @Test public void invalidationPrecedesReplacementAndWithdrawal() throws Exception {
        var c=new DimensionCache();
        var k=new SectionKey(4,0,0,0);
        c.roots.add(k);
        c.published.put(k,new LodStore.Meta(UUID.randomUUID(),1,0,false,0,100));
        var output=new ArrayList<Packet>();
        try (var bg=workers(1)) {
            var sub=new Subscription(null,HELLO,4,bg.plans,output::add);
            sub.tick(0,0,0,0,c);
            fence(bg);
            sub.tick(0,0,0,1,c);
            c.revision++;
            c.published.put(k,new LodStore.Meta(UUID.randomUUID(),1,0,true,1,100));
            sub.tick(0,0,0,10,c);
            sub.request(Packet.batch(Packet.Kind.REQUEST,sub.session,output.getLast().entries()));
            fence(bg);
            sub.tick(0,0,0,11,c);
            sub.tick(2000,0,0,20,c);
            fence(bg);
            sub.tick(2000,0,0,21,c);
            assertEquals(List.of(Packet.Kind.SERVER_SETTINGS,Packet.Kind.MANIFEST,Packet.Kind.INVALIDATE,
                    Packet.Kind.MANIFEST,Packet.Kind.WITHDRAW),output.stream().map(Packet::kind).toList());
            assertEquals(output.get(1).entries().getFirst().hash(),output.get(2).entries().getFirst().hash());
            assertEquals(output.get(3).entries().getFirst().hash(),output.get(4).entries().getFirst().hash());
            sub.close();
        }
    }

    @Test public void requestsArrivingDuringPlanningSurviveFailedSendAndStayCoarseFirst() throws Exception {
        var cfg=new SyncConfig();
        cfg.minFreeDiskBytes=0;
        var path=temp.getRoot().toPath().resolve("packets.mv");
        var output=new ArrayList<Packet>();
        var reject=new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var bg=workers(4);var db=new LodStore(path,cfg,List.of(new LodStore.Dimension(M3Test.ID,0,64)))) {
            var c=new DimensionCache(bg.analysis);
            c.attach(db,M3Test.ID,M3Test.context);
            var snapshots=M3Test.context.parse(M3Test.nbt(0,0,"full"));
            c.apply(Map.of(ChunkPos.asLong(0,0),snapshots),true);
            db.flush();
            c.drain();
            var sub=new Subscription(null,HELLO,4,bg.plans,p->{
                if (p.kind()==Packet.Kind.SECTIONS && reject.getAndSet(false)) return false;
                return output.add(p);
            });
            sub.tick(0,0,0,0,c);
            fence(bg);
            sub.tick(0,0,0,1,c);
            var manifest=output.getLast().entries();
            assertEquals(4,manifest.size());
            sub.tick(0,0,90,10,c);
            fence(bg); // completed but not yet adopted
            sub.request(Packet.batch(Packet.Kind.REQUEST,sub.session,manifest.reversed()));
            sub.tick(0,0,90,11,c);
            assertFalse(reject.get());
            assertEquals(0,sub.bodiesSent);
            sub.tick(0,0,90,12,c);
            sub.tick(0,0,90,13,c);
            assertEquals(4,sub.bodiesSent);
            var bodies=output.getLast().entries();
            assertEquals(manifest.stream().map(Packet.Entry::key).toList(),bodies.stream().map(Packet.Entry::key).toList());
            for (var e:bodies) SectionCodec.decode(e.hash(),e.wire());
            sub.close();
        }
    }

    private static void identical(Map<SectionKey,Blob> a,Map<SectionKey,Blob> b) throws Exception {
        assertEquals(a.keySet(),b.keySet());
        for (var k:a.keySet()) {
            var x=a.get(k);
            var y=b.get(k);
            assertEquals(x.hash(),y.hash());
            assertEquals(x.visible(),y.visible());
            assertEquals(x.empty(),y.empty());
            assertArrayEquals(x.wire(),y.wire());
            assertEquals(SectionCodec.decode(x.hash(),x.wire()).known(),SectionCodec.decode(y.hash(),y.wire()).known());
        }
    }

    @Test public void deterministicParallelColumnsMipsAndProjection() throws Exception {
        var root=temp.getRoot().toPath();
        var context=fixture(root);
        try (var one=workers(1);var four=workers(4)) {
            var a=batch(root,context,one.analysis);
            assertEquals(Set.of(1,2,3,4),new HashSet<>(a.canonical().keySet().stream().map(SectionKey::level).toList()));
            assertTrue(a.canonical().keySet().stream().anyMatch(k->!a.canonical().get(k).hash().equals(a.views().get(k).hash())));
            for (int i=0;i<3;i++) {
                var b=batch(root,context,four.analysis);
                identical(a.canonical(),b.canonical());
                identical(a.views(),b.views());
            }
        }
    }

    @Test public void poolsDrainOnRepeatedShutdownAndOnFailedAnalysis() throws Exception {
        for (int n:List.of(1,4)) {
            var bg=workers(n);
            var done=new CountDownLatch(1);
            try (bg) {
                for (var pool:List.of(bg.plans,bg.analysis)) {
                    var thread=pool.submit(Thread::currentThread).get();
                    assertTrue(thread.isDaemon());
                    assertEquals(Thread.MIN_PRIORITY,thread.getPriority());
                }
                assertThrows(CompletionException.class,()->Background.map(bg.analysis,List.of(0,1),i->{
                    if (i==0) throw new IllegalStateException();
                    done.countDown();
                    return i;
                }));
                assertEquals(0,done.getCount());
            }
            assertTrue(bg.plans.isTerminated());
            assertTrue(bg.analysis.isTerminated());
        }
    }
}
