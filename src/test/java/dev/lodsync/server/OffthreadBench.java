package dev.lodsync.server;

import dev.lodsync.*;
import dev.lodsync.core.*;
import net.minecraft.nbt.*;
import net.minecraft.world.level.LevelHeightAccessor;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.Assert.*;

/** Synthetic data only. Run via ./gradlew --offline m6Bench. */
public final class OffthreadBench {
    static final Packet HELLO=new Packet(Packet.Kind.HELLO,0,1,M3Test.ID,512,List.of(),12288);
    static Background workers(int n) {
        var cfg=new SyncConfig();
        cfg.analysisWorkers=n;
        cfg.planWorkers=1;
        return new Background(cfg);
    }

    static DimensionCache scene() {
        var c=new DimensionCache();
        for (int x=-18;x<18;x++) for (int z=-18;z<18;z++) for (int y=0;y<2;y++) {
            var key=new SectionKey(4,x,y,z);
            c.roots.add(key);
            tree(c,key);
        }
        return c;
    }
    private static void tree(DimensionCache c,SectionKey k) {
        c.published.put(k,new LodStore.Meta(new UUID(0,k.packed()),255,0,false,1,123));
        if (k.level()>1 && Rings.distance(k,0,0,false)<=8<<k.level())
            for (int i=0;i<8;i++) tree(c,k.child(i));
    }

    private static double ms(long ns) { return ns/1e6; }
    private static double percentile(long[] samples,double p) {
        return ms(Arrays.stream(samples).sorted().toArray()[(int)Math.ceil(samples.length*p)-1]);
    }
    private static void planning() throws Exception {
        var c=scene();
        var oldRoots=new HashSet<>(c.roots);
        var oldIndex=new HashMap<>(c.published);
        int n=41;
        long[] sync=new long[n],submit=new long[n],adopt=new long[n],total=new long[n],elapsed=new long[n];
        try (var pools=workers(1)) {
            for (int i=-12;i<n;i++) {
                int x=i%6,z=i%4;
                float yaw=15*i;
                var rings=new HashMap<SectionKey,Rings>();
                long a=System.nanoTime();
                var expected=StreamPlan.build(x,z,yaw,0,4,512,8,12288,oldRoots,oldIndex,rings);
                var order=List.copyOf(expected.keySet());
                rings.keySet().retainAll(expected.keySet());
                long b=System.nanoTime();
                if (i==-12) pools.plans.submit(Subscription::warmup).get();
                var sub=new Subscription(null,HELLO,4,pools.plans,p->true);
                long start=System.nanoTime();
                sub.tick(x,z,yaw,0,c);
                long queued=System.nanoTime();
                // FIFO fence represents the idle interval between ticks, outside both timings.
                pools.plans.submit(()->{}).get(10,TimeUnit.SECONDS);
                long ready=System.nanoTime();
                sub.tick(x,z,yaw,1,c);
                long end=System.nanoTime();
                assertEquals(expected,sub.desired());
                assertEquals(order,List.copyOf(sub.desired().keySet()));
                sub.close();
                if (i==-12) System.out.printf("first sync=%.4f submit=%.4f adopt=%.4f ms%n",ms(b-a),ms(queued-start),ms(end-ready));
                if (i<0) continue;
                sync[i]=b-a;
                submit[i]=queued-start;
                adopt[i]=end-ready;
                total[i]=submit[i]+adopt[i];
                elapsed[i]=end-start;
                if (i==0) System.out.printf("radius=512 anchor=8 roots=%d index=%d entries=%d n=%d%n",c.roots.size(),c.published.size(),expected.size(),n);
            }
        }
        for (var e:List.of(Map.entry("sync",sync),Map.entry("submit",submit),Map.entry("adopt+manifest",adopt),
                Map.entry("main sum",total),Map.entry("async wall incl fence",elapsed)))
            System.out.printf("%s p50=%.4f p95=%.4f max=%.4f ms%n",e.getKey(),
                    percentile(e.getValue(),.5),percentile(e.getValue(),.95),percentile(e.getValue(),1));
    }

    // Sixteen distinct zlib chunks with a 192-block column, mixed material,
    // exposed air and variable lighting. No world, server or network required.
    static final int COLUMNS=16;
    static Anvil.Context fixture(Path root) throws IOException {
        var buf=ByteBuffer.allocate(2<<20);
        var random=new Random(643);
        int sector=2;
        for (int x=0;x<COLUMNS;x++) {
            var tag=M3Test.nbt(x,0,"minecraft:full");
            var sections=new ListTag();
            for (int y=0;y<12;y++) {
                var section=new CompoundTag();
                section.putByte("Y",(byte)y);
                var states=new CompoundTag();
                var palette=new ListTag();
                for (String block:List.of("stone","dirt","grass_block","air","water","granite","sand","oak_leaves")) {
                    var value=new CompoundTag();
                    value.putString("Name","minecraft:"+block);
                    palette.add(value);
                }
                states.put("palette",palette);
                var data=new long[256];
                for (int i=0;i<4096;i++) {
                    int id=y<10?random.nextInt(2):random.nextInt(8);
                    data[i>>4]|=(long)id<<(4*(i&15));
                }
                states.putLongArray("data",data);
                section.put("block_states",states);
                byte[] light=new byte[2048];
                random.nextBytes(light);
                section.putByteArray("BlockLight",light);
                sections.add(section);
            }
            tag.put("sections",sections);
            var bytes=M3Test.compressedNbt(2,tag);
            int sectors=(bytes.length+5+4095)/4096;
            buf.putInt(4*x,(sector<<8)|sectors);
            buf.position(sector*4096).putInt(bytes.length+1).put((byte)2).put(bytes);
            sector+=sectors;
        }
        Files.write(root.resolve("r.0.0.mca"),Arrays.copyOf(buf.array(),sector*4096));
        return new Anvil.Context(LevelHeightAccessor.create(0,192),M3Test.context.factory(),true);
    }

    record Output(Map<SectionKey,SectionCodec.Blob> canonical,Map<SectionKey,SectionCodec.Blob> views) {}
    static Output batch(Path root,Anvil.Context context,Executor executor) throws IOException {
        var columns=new ArrayList<Integer>();
        for (int i=0;i<COLUMNS;i++) columns.add(i);
        var snapshots=new ArrayList<Pyramid.Snapshot>();
        try (var file=new Anvil(root,0,0)) {
            for (var column:Background.map(executor,columns,x->{
                try { return context.parse(file.read(x,0)); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            })) snapshots.addAll(column);
        }
        var py=new Pyramid(null,2048,true,SyncConfig.get(),executor);
        var result=py.apply(snapshots);
        assertEquals(0,result.errors());
        var views=new HashMap<SectionKey,SectionCodec.Blob>();
        for (var entry:Background.map(executor,result.changed().entrySet(),e->{
            try { return Map.entry(e.getKey(),FarView.project(e.getValue(),3)); }
            catch (IOException ex) { throw new UncheckedIOException(ex); }
        })) views.put(entry.getKey(),entry.getValue());
        return new Output(result.changed(),views);
    }

    private static void throughput(Path root) throws Exception {
        var ctx=fixture(root);
        int n=15;
        var single=new long[n];
        var multi=new long[n];
        try (var one=workers(1);var four=workers(4)) {
            for (int i=-7;i<n;i++) {
                for (int j=0;j<2;j++) {
                    boolean serial=((i+j)&1)==0;
                    var pool=serial?one:four;
                    long start=System.nanoTime();
                    var result=batch(root,ctx,pool.analysis);
                    long end=System.nanoTime();
                    if (i==0 && j==0) System.out.printf("columns=%d sections=%d bytes=%d n=%d%n",COLUMNS,result.canonical.size(),
                            result.views.values().stream().mapToInt(b->b.wire().length).sum(),n);
                    if (i>=0) (serial?single:multi)[i]=end-start;
                }
            }
        }
        for (var samples:List.of(single,multi))
            System.out.printf("analysisWorkers=%d median=%.3f ms p95=%.3f ms median throughput=%.1f columns/s%n",
                    samples==single?1:4,percentile(samples,.5),percentile(samples,.95),COLUMNS*1000/percentile(samples,.5));
        System.out.printf("median speedup=%.3fx%n",percentile(single,.5)/percentile(multi,.5));
    }
    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        System.out.println("JVM="+Runtime.version()+" processors="+Runtime.getRuntime().availableProcessors());
        M3Test.setup();
        planning();
        var root=Files.createTempDirectory("lod-m6-");
        try { throughput(root); }
        finally {
            Files.deleteIfExists(root.resolve("r.0.0.mca"));
            Files.delete(root);
        }
    }
}
