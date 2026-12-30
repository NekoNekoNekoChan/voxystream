package dev.lodsync.server;

import dev.lodsync.*;
import dev.lodsync.core.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import static dev.lodsync.Packet.Kind.*;
import static org.junit.Assert.*;

/** No sockets, database, GPU or wall-clock sleeps. Reconstruct sibling masks from a complete WIRE trace. */
public final class ReleaseBench {
    static final long STEP=50_000_000L;
    static final int X=-78088,Z=-27056;
    static DimensionCache trace(int radius) throws Exception {
        var c=new DimensionCache();
        var sizes=new LinkedHashMap<SectionKey,Integer>();
        var masks=new HashMap<SectionKey,Integer>();
        var pattern=Pattern.compile("WIRE ([1-4]) ([0-9]+) ([0-9]+) ");
        for (var line:Files.readAllLines(Path.of("bench/m5/clientT"+radius+".log"))) {
            var match=pattern.matcher(line);
            if (!match.find()) continue;
            var k=SectionKey.unpack(Long.parseLong(match.group(2)));
            assertNull(sizes.put(k,Integer.parseInt(match.group(3))));
            if (k.level()<4) masks.merge(k.parent(),1<<k.slot(),(a,b)->a|b);
        }
        sizes.forEach((k,size)->add(c,k,size,masks.getOrDefault(k,1)));
        assertEquals(radius==512?3015:1743,c.published.size());
        return c;
    }
    static void add(DimensionCache c,SectionKey k,int size,int mask) {
        c.publishMemory(k,new SectionCodec.Blob(new UUID(0,k.packed()),new byte[size],mask,0));
    }
    static void fence(Background bg) throws Exception {
        int n=bg.plans.getCorePoolSize();
        var barrier=new CyclicBarrier(n+1);
        for (int i=0;i<n;i++) bg.plans.submit(()->barrier.await(10,TimeUnit.SECONDS));
        barrier.await(10,TimeUnit.SECONDS);
    }

    static final class Peer {
        final Subscription sub;
        final ArrayDeque<Packet.Entry> queue=new ArrayDeque<>();
        final Set<SectionKey> seen=new HashSet<>();
        boolean writable=true,hot;
        int tick,first=-1,l4=-1,done=-1,manifest,inflight,prev=4;
        Peer(Background bg,int radius,boolean hot) {
            this.hot=hot;
            var hello=new Packet(HELLO,0,1,"minecraft:overworld",radius,List.of(),12288);
            sub=new Subscription(hello,bg.plans,this::receive,()->writable);
        }
        boolean receive(Packet p) {
            if (p.kind()==MANIFEST) {
                manifest+=p.entries().size();
                if (!hot) queue.addAll(p.entries());
            }
            if (p.kind()==SECTIONS) for (var e:p.entries()) {
                assertTrue(seen.add(e.key()));
                assertTrue(e.key().level()<=prev);
                prev=e.key().level();
                inflight--;
                if (first<0) first=tick;
                if (prev==4) l4=tick;
            }
            return true;
        }
        void reply() {
            var batch=new ArrayList<Packet.Entry>();
            while (inflight<128 && batch.size()<Packet.BATCH && !queue.isEmpty()) {
                batch.add(queue.removeFirst().reference());
                inflight++;
            }
            if (!batch.isEmpty()) sub.request(Packet.batch(REQUEST,sub.session,batch));
        }
    }
    private static void run(Background bg,DimensionCache cache,int radius,int n,int global,int rate,boolean hot) throws Exception {
        SyncConfig.manager().set("globalBytesPerSecond",""+global);
        SyncConfig.manager().set("bytesPerSecond",""+rate);
        var schedule=new Outbound();
        var peers=new ArrayList<Peer>();
        for (int i=0;i<n;i++) peers.add(new Peer(bg,radius,hot));
        var subs=peers.stream().map(p->p.sub).toList();
        int count=cache.published.size();
        double[] planning=new double[2];
        long start=System.nanoTime(),sent=0;
        double mean=0,sd=0,jain=0;
        var times=new ArrayList<Long>();
        int tick=0;
        for (;tick<40000;tick++) {
            for (var p:peers) { p.tick=tick; p.reply(); }
            long a=System.nanoTime();
            for (var sub:subs) sub.prepare(X,Z,160,tick,cache,false);
            long b=System.nanoTime();
            if (tick<2) planning[tick]=(b-a)/1e6;
            schedule.tick(subs,start+tick*STEP);
            times.add(System.nanoTime()-a);
            if (tick<=22) fence(bg); // deterministic one-tick planner latency, outside timing
            if (tick==1) assertEquals(count,subs.getFirst().desired().size());
            sent=subs.stream().mapToLong(s->s.sent).sum();
            assertTrue(sent<=(long)global*tick/20+SyncConfig.get().globalBurstBytes);
            for (var p:peers) if (p.done<0 && (hot?p.manifest:p.seen.size())==count) p.done=tick;
            if (!hot && mean==0 && peers.stream().allMatch(p->p.seen.size()>=count/2)) {
                double scale=20.0/(tick*1024);
                mean=sent*scale/n;
                double squares=0;
                for (var sub:subs) squares+=Math.pow(sub.sent*scale,2);
                sd=Math.sqrt(Math.max(0,squares/n-mean*mean));
                jain=n*mean*mean/squares;
            }
            if (peers.stream().allMatch(p->p.done>=0)) break;
        }
        assertTrue(tick<40000);
        times.sort(Long::compare);
        System.out.printf(Locale.ROOT,"radius=%d n=%d globalKiB=%d playerKiB=%d hot=%s firstLast=%s l4Last=%s allLast=%.2f billed=%d bodyEach=%d totalKiBs=%.2f midpointMean=%.2f sd=%.4f variance=%.5f Jain=%.8f submitMs=%.4f adoptMs=%.4f p95TickMs=%.4f%n",
                radius,n,global/1024,rate/1024,hot,hot?"NA":peers.stream().mapToInt(p->p.first).max().orElseThrow()/20.,
                hot?"NA":peers.stream().mapToInt(p->p.l4).max().orElseThrow()/20.,tick/20.,sent,subs.getFirst().compressed,
                sent*20./tick/1024,mean,sd,sd*sd,jain,planning[0],planning[1],times.get((int)Math.ceil(times.size()*.95)-1)/1e6);
        subs.forEach(Subscription::close);
    }
    public static void main(String[] args) throws Exception {
        var dir=Files.createTempDirectory("lod-m8-");
        var path=dir.resolve("voxystream.json");
        SyncConfig.init(path);
        try (var bg=new Background(SyncConfig.get())) {
            var small=trace(256);
            var large=trace(512);
            int mib=1<<20;
            System.out.println("JDK="+Runtime.version()+" planWorkers="+SyncConfig.get().planWorkers+" warmup");
            run(bg,large,512,10,8*mib,2*mib,false);
            System.out.println("Measured");
            for (boolean hot:List.of(false,true)) {
                run(bg,small,256,1,8*mib,2*mib,hot);
                run(bg,large,512,1,8*mib,2*mib,hot);
            }
            for (int rate:List.of(64,128,256,1024)) run(bg,large,512,1,8*mib,rate*1024,false);
            for (int n:List.of(10,20)) for (int cap:List.of(2,8)) run(bg,large,512,n,cap*mib,2*mib,false);
            run(bg,large,512,50,mib/2,256*1024,false);
        } finally { Files.deleteIfExists(path); Files.delete(dir); }
    }
}
