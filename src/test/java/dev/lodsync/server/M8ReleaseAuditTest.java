package dev.lodsync.server;

import dev.lodsync.*;
import dev.lodsync.core.*;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.util.*;
import java.util.concurrent.*;
import static dev.lodsync.Packet.Kind.*;
import static dev.lodsync.server.ReleaseBench.*;
import static org.junit.Assert.*;

public class M8ReleaseAuditTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Background bg;
    private final DimensionCache cache=new DimensionCache();
    private final Outbound scheduler=new Outbound();
    private final List<Peer> peers=new ArrayList<>();
    private final SectionKey root=new SectionKey(4,0,0,0);
    private long start;
    @Before public void setup() throws Exception {
        SyncConfig.init(tmp.newFolder().toPath().resolve("voxystream.json"));
        bg=OffthreadBench.workers(1);
        set("globalBurstBytes",131072);
        set("burstBytes",131072);
        set("globalBytesPerSecond",65536);
        start=System.nanoTime();
    }
    @After public void close() throws Exception {
        peers.forEach(p->p.sub.close());
        bg.close();
        SyncConfig.init(tmp.newFolder().toPath().resolve("defaults.json"));
    }
    private void set(String key,int value) throws Exception { SyncConfig.manager().set(key,""+value); }
    private Peer join() {
        var p=new Peer(bg,512,false);
        peers.add(p);
        return p;
    }
    private void tick(int tick) throws Exception {
        for (var p:peers) {
            p.tick=tick;
            p.reply();
            p.sub.prepare(0,0,0,tick,cache,false);
        }
        scheduler.tick(peers.stream().map(p->p.sub).toList(),start+tick*STEP);
        if (tick<=22) fence(bg);
    }
    @Test public void twentyPeersHardCapEveryWindowAndTailProgress() throws Exception {
        for (int i=0;i<100;i++) add(cache,new SectionKey(4,i%10,0,i/10),2100+i*15,1);
        for (int i=0;i<20;i++) join();
        long[] sent=new long[501];
        for (int t=0;t<sent.length;t++) {
            tick(t);
            sent[t]=peers.stream().mapToLong(p->p.sub.sent).sum();
            assertTrue(sent[t]<=131072+65536L*t/20);
            for (int i=0;i<t;i++) assertTrue(sent[t]-sent[i]<=131072+65536L*(t-i)/20);
        }
        for (var peer:peers) {
            assertTrue(peer.seen.size()>=20);
            assertEquals(sent[500]/20.,peer.sub.sent,4096);
        }
    }
    @Test public void largeFrameSharesTinyGlobalRateWithNineteenSmallFlows() throws Exception {
        add(cache,root,SectionCodec.MAX_WIRE,1);
        for (int i=1;i<=200;i++) add(cache,new SectionKey(4,i%14+1,0,i/14),1024,1);
        for (int i=0;i<20;i++) join();
        for (int t=0;t<1450;t++) {
            tick(t);
            if (t==1) for (var p:peers.subList(0,19)) p.queue.removeIf(e->e.key().equals(root));
        }
        assertTrue(peers.getLast().seen.contains(root));
        for (var peer:peers) assertFalse(peer.seen.isEmpty());
    }
    @Test public void splitRateStrictOrderAndIndivisibleMaximum() throws Exception {
        var key=root;
        for (int i=4;i>0;i--) {
            add(cache,key,SectionCodec.MAX_WIRE,1);
            key=key.child(0);
        }
        set("maxBatchBytes",4096);
        for (int rate:new int[]{65536,131072}) {
            set("globalBytesPerSecond",rate);
            set("bytesPerSecond",rate);
            var p=join();
            start=System.nanoTime()+rate*1_000_000L;
            for (int t=0;t<145;t++) tick(t);
            assertEquals(4,p.seen.size());
            assertEquals(1,p.prev);
            assertEquals(4L*SectionCodec.MAX_WIRE,p.sub.compressed);
            peers.clear();
            p.sub.close();
        }
    }
    @Test public void newcomerHorizonOutranksExistingRefinementWithoutStarvingIt() throws Exception {
        // All 8 roots and their visible descendants fit the refinement rings around the origin.
        for (int i=0;i<8;i++) {
            var k=new SectionKey(4,0,i,0);
            for (int l=4;l>0;l--) {
                add(cache,k,l>=3?8192:l==2?1024:32768,1);
                k=k.child(0);
            }
        }
        var old=join();
        int arrival=0;
        while (old.prev!=1 && arrival<30) tick(arrival++);
        assertEquals(1,old.prev);
        long before=old.sub.sent;
        var fresh=join();
        for (int t=arrival;t<arrival+31;t++) tick(t);
        assertTrue(fresh.seen.size()>=7);
        assertTrue(old.sub.sent>before);
        assertTrue(fresh.sub.sent>old.sub.sent-before);
    }
    @Test public void actualNettyWatermarkAndUnwritableResume() throws Exception {
        var ch=new EmbeddedChannel();
        try {
            assertFalse(Subscription.writable(null));
            assertTrue(Subscription.writable(ch));
            ch.unsafe().outboundBuffer().setUserDefinedWritability(1,false);
            assertFalse(Subscription.writable(ch));
            ch.unsafe().outboundBuffer().setUserDefinedWritability(1,true);
            assertTrue(Subscription.writable(ch));
        } finally { ch.finishAndReleaseAll(); }
        assertFalse(Subscription.writable(ch));
        add(cache,root,60000,1);
        var p=join();
        p.writable=false;
        tick(0); tick(1);
        assertEquals(0,p.sub.sent);
        p.writable=true;
        tick(2);
        assertEquals(1,p.manifest);
        long before=p.sub.sent;
        p.writable=false;
        for (int i=3;i<20;i++) tick(i);
        assertEquals(before,p.sub.sent);
        p.writable=true;
        tick(20); tick(21);
        assertEquals(1,p.sub.bodiesSent);
        assertEquals(60000,p.sub.compressed);
    }
    @Test public void changingRevisionAndMovementAndBlockedReplanStillAnnounce() throws Exception {
        for (int i=0;i<400;i++) add(cache,new SectionKey(4,i%20-10,0,i/20-10),300,1);
        var p=join();
        for (int i=0;i<3;i++) {
            cache.revision++;
            p.sub.tick(i,0,15*i,i,cache);
            fence(bg);
        }
        assertTrue(p.manifest>0);
        var gate=new CountDownLatch(1);
        bg.plans.submit(()->gate.await(5,TimeUnit.SECONDS));
        try {
            p.sub.tick(4,0,90,20,cache);
            int before=p.manifest;
            for (int t=21;t<=25;t++) p.sub.tick(t-16,0,90,t,cache);
            assertTrue(p.manifest>before);
        } finally { gate.countDown(); }
        fence(bg);
        for (int i=26;i<45;i++) { p.sub.tick(9,0,90,i,cache); fence(bg); }
        assertEquals(400,p.manifest);
    }
    @Test public void rejectedPlannerRetriedOffThread() throws Exception {
        var gate=new CountDownLatch(1);
        var busy=new CountDownLatch(1);
        bg.plans.submit(()->{ busy.countDown();return gate.await(5,TimeUnit.SECONDS); });
        assertTrue(busy.await(3,TimeUnit.SECONDS));
        add(cache,root,100,1);
        var p=join();
        try {
            while (bg.plans.getQueue().remainingCapacity()>0) bg.plans.execute(()->{});
            p.sub.tick(0,0,0,0,cache);
            assertTrue(p.sub.desired().isEmpty());
        } finally { gate.countDown(); }
        var drained=new CountDownLatch(1);
        bg.plans.getQueue().put(drained::countDown);
        assertTrue(drained.await(3,TimeUnit.SECONDS));
        p.sub.tick(0,0,0,2,cache);
        fence(bg);
        p.sub.tick(0,0,0,3,cache);
        assertEquals(1,p.manifest);
        bg.plans.shutdown();
        p.sub.tick(1,0,0,30,cache);
        assertEquals(1,p.manifest);
    }
    @Test public void rotatingFirstSenderAndLiveGlobalShrink() throws Exception {
        set("globalBytesPerSecond",8388608);
        for (int i=0;i<240;i++) add(cache,new SectionKey(4,i%16,0,i/16),2000,1);
        var starts=new ArrayList<Integer>();
        var clients=new ArrayList<Subscription>();
        for (int i=0;i<3;i++) {
            int id=i;
            clients.add(new Subscription(OffthreadBench.HELLO,bg.plans,p->starts.add(id),()->true));
        }
        for (int t=0;t<3;t++) {
            starts.clear();
            for (var client:clients) client.prepare(0,0,0,t,cache,false);
            scheduler.tick(clients,start+t*STEP);
            assertEquals(t,(int)starts.getFirst());
            fence(bg);
        }
        set("globalBytesPerSecond",65536);
        assertTrue(Outbound.limits().contains("globalBytesPerSecond=65536 "));
        long base=clients.stream().mapToLong(c->c.sent).sum();
        for (int t=3;t<=30;t++) {
            for (var client:clients) {
                var batch=client.desired().values().stream().skip((t-3)*8L).limit(8).toList();
                client.request(Packet.batch(REQUEST,client.session,batch));
                client.prepare(0,0,0,t,cache,false);
            }
            scheduler.tick(clients,start+t*STEP);
            assertTrue(clients.stream().mapToLong(c->c.sent).sum()-base<=131072+65536L*(t-2)/20);
        }
        clients.forEach(Subscription::close);
    }

    @Test public void overloadedServerThrottlesReplansEvenDuringConflicts() throws Exception {
        var p=join();
        add(cache,root,1024,1);
        long initial=bg.plans.getTaskCount();
        for (int i=0;i<40;i++) {
            cache.revision++;
            p.sub.prepare(i,0,0,i,cache,true);
            fence(bg);
        }
        assertEquals(2,bg.plans.getTaskCount()-initial-40);
    }

    @Test public void coalescedHelloAndForgedFlood() throws Exception {
        var h=new Handshake();
        var p=join();
        var hello=OffthreadBench.HELLO;
        h.offer(hello);
        assertSame(hello,h.poll(1,null,hello.dimension()));
        for (int i=0;i<10000;i++) {
            h.offer(new Packet(HELLO,0,i,hello.dimension(),512,List.of(),128));
            assertNull(h.poll(i+2,p.sub,hello.dimension()));
        }
        assertEquals(9999,h.poll(3_000_000_000L,p.sub,hello.dimension()).challenge());
        add(cache,root,100,1);
        tick(0); tick(1);
        var e=p.queue.remove();
        var forged=new Packet.Entry(root,UUID.randomUUID(),0,0,Map.of(),null);
        p.sub.request(Packet.batch(REQUEST,p.sub.session+1,List.of(e)));
        for (int i=0;i<1000;i++) p.sub.request(Packet.batch(REQUEST,p.sub.session,List.of(forged)));
        p.sub.request(Packet.batch(REQUEST,p.sub.session,List.of(e)));
        tick(2);
        assertEquals(0,p.sub.bodiesSent);
        for (int t=3;t<20;t++) {
            p.sub.request(Packet.batch(REQUEST,p.sub.session,List.of(e,e)));
            tick(t);
        }
        assertEquals(1,p.sub.bodiesSent);
    }
}
