package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.*;
import dev.lodsync.core.SectionCodec.*;
import org.h2.mvstore.MVStore;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

public class M4Test {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final String[] BLOCKS={"","stone[]","andesite[]","diorite[]","granite[]","deepslate[axis=y]",
            "oak_leaves[distance=1,persistent=false,waterlogged=false]","water[level=0]","glass[]","oak_slab[type=top,waterlogged=false]"};
    private static String symbol(long id) { return "minecraft:"+BLOCKS[VoxelId.block(id)]+"|minecraft:plains"; }
    private static String at(Data d,int i) { return d.palette()[d.indices()[i]]; }
    private static Data decode(Blob b) throws IOException { return SectionCodec.decode(b.hash(),b.wire()); }
    static Blob noisyRock() throws IOException {
        var random=new Random(412);
        var cells=new long[SectionCodec.SIZE];
        var known=new BitSet();
        known.set(0,cells.length);
        for (int i=0;i<cells.length;i++) {
            int x=i&31,z=(i>>5)&31,y=i>>10;
            int block=(x<9 && y>14 || y>26 || z==7 && y>18)?0:1+random.nextInt(5);
            cells[i]=VoxelId.of(block,0,random.nextInt(16),random.nextInt(16));
        }
        for (int i=6;i<=9;i++) cells[SectionKey.index(i*3,9,10)]=VoxelId.of(i,0,12,10);
        known.clear(SectionKey.index(15,15,15));
        return SectionCodec.encode(cells,known,M4Test::symbol);
    }

    @Test public void sixFacesAndExactShell() throws Exception {
        Blob raw=noisyRock(),view=FarView.project(raw,3);
        Data a=decode(raw),b=decode(view);
        assertEquals(a.known(),b.known());
        assertEquals(a.empty(),b.empty());
        assertEquals(a.visible(),b.visible());
        assertTrue(view.wire().length<raw.wire().length*0.7);
        int culled=0,lit=0;
        var interior=new HashSet<String>();
        for (int i=0;i<32768;i++) {
            int x=i&31,z=i>>5&31,y=i>>10;
            boolean internal=x>0 && x<31 && z>0 && z<31 && y>0 && y<31;
            boolean rock=internal,air=internal;
            if (internal) for (int delta:new int[]{0,1,-1,32,-32,1024,-1024}) {
                rock&=a.known().get(i+delta) && FarView.opaque(at(a,i+delta));
                air&=a.known().get(i+delta) && at(a,i+delta).isEmpty();
            }
            if (rock) {
                assertTrue(FarView.opaque(at(b,i)));
                interior.add(at(b,i));
                assertEquals(0,b.light()[i]);
                culled++;
            } else {
                assertEquals(at(a,i),at(b,i));
                if (!air) assertEquals(a.light()[i],b.light()[i]);
                else for (int shift:new int[]{0,4}) {
                    int before=(a.light()[i]>>shift)&15,after=(b.light()[i]>>shift)&15;
                    assertTrue(after==before || before>0 && after==before+1);
                    if (after!=before) lit++;
                }
            }
        }
        assertEquals(1,interior.size());
        assertTrue(culled>15000 && lit>500);
        assertFalse(FarView.opaque("mod:stone[]|minecraft:plains"));
        for (int i=6;i<=9;i++) assertFalse(FarView.opaque(symbol(VoxelId.of(i,0,0,0))));
    }

    @Test public void switchesAndStorageAreIndependent() throws Exception {
        var c=new SyncConfig();
        Blob source=noisyRock();
        assertEquals(3,FarView.profile(1,c));
        c.cullInteriorAllLevels=false;
        assertEquals(0,FarView.profile(1,c));
        for (int l=2;l<=4;l++) assertEquals(3,FarView.profile(l,c));
        c.simplifyFarLight=false;
        assertArrayEquals(decode(source).light(),decode(FarView.project(source,FarView.profile(2,c))).light());
        c.cullFarInterior=false;
        assertSame(source,FarView.project(source,FarView.profile(2,c)));
        c.simplifyFarLight=true;
        var simple=decode(FarView.project(source,FarView.profile(2,c)));
        assertArrayEquals(decode(source).indices(),simple.indices());
        assertFalse(Arrays.equals(decode(source).light(),simple.light()));
        byte[] disk=SectionCodec.compact(source);
        assertArrayEquals(source.wire(),SectionCodec.expand(source.hash(),disk).wire());
        assertThrows(IOException.class,()->SectionCodec.expand(UUID.randomUUID(),disk));
    }

    @Test public void compactAllBitWidths() throws Exception {
        var bits=new BitSet();
        bits.set(0,32768);
        var data=new long[32768];
        for (int n:new int[]{1,2,3,5,9,17,33,65,129,257}) {
            var random=new Random(21);
            for (int i=0;i<data.length;i++) data[i]=VoxelId.of(1+(i<n?i:random.nextInt(n)),0,0,0);
            var b=SectionCodec.encode(data,bits,v->"s"+VoxelId.block(v));
            byte[] disk=SectionCodec.compact(b);
            assertSame(b.wire(),disk);
            var decoded=decode(b);
            for (int i=0;i<data.length;i++) assertEquals("s"+VoxelId.block(data[i]),at(decoded,i));
            assertArrayEquals(b.wire(),SectionCodec.expand(b.hash(),disk).wire());
        }
        // A sparse, non-byte-aligned three-bit stream with noisy material boundaries.
        for (int i=0;i<data.length;i++) data[i]=VoxelId.of(1+(i%1531<600?i%7:0),0,0,0);
        var sample=SectionCodec.encode(data,bits,v->"s"+VoxelId.block(v));
        byte[] disk=SectionCodec.compact(sample);
        assertArrayEquals(sample.wire(),SectionCodec.expand(sample.hash(),disk).wire());
        assertTrue(disk.length<2048);
        assertSame(sample.wire(),disk);
    }

    @Test public void isolateV1PreserveAuthorityAndRollbackProfile() throws Exception {
        var path=tmp.getRoot().toPath().resolve("lod_v1.mv");
        var c=new SyncConfig();
        c.minFreeDiskBytes=0;
        var dims=List.of(new LodStore.Dimension("test",-64,1520));
        var key=new SectionKey(2,0,0,0);
        Blob raw=noisyRock(),view=FarView.project(raw,3);
        var meta=new LodStore.Meta(raw.hash(),raw.visible(),raw.empty(),true,42,raw.wire().length);
        try (var mv=MVStore.open(path.toString())) {
            var h=mv.openMap("header");
            h.put("schemaVersion","1");
            h.put("mipRuleVersion","1");
            h.put("dimension/test","test minY=-64 height=1520");
            mv.openMap("meta/test").put(key.packed(),meta.pack());
            mv.openMap("blobs/test").put(key.packed(),raw.wire());
            mv.openMap("prewarm_state/test").put(1L,new byte[144]);
            mv.openMap("column_source/test").put(2L,44L);
        }
        byte[] before=Files.readAllBytes(path);
        assertThrows(IOException.class,()->new LodStore(path,c,dims));
        assertArrayEquals(before,Files.readAllBytes(path));
        var current=path.resolveSibling(LodStore.fileName(c));
        c.cullFarInterior=c.simplifyFarLight=false;
        try (var db=new LodStore(current,c,dims)) {
            var table=db.tables.get("test");
            table.stage(Map.of(key,raw),Map.of(2L,0),true);
            table.checkpoint(1L,new byte[144]);
        }
        c.cullFarInterior=c.simplifyFarLight=true;
        long epoch=-1;
        for (int pass=0;pass<3;pass++) {
            var index=new HashMap<SectionKey,LodStore.Meta>();
            try (var db=new LodStore(current,c,dims)) {
                var t=db.tables.get("test");
                t.drain(index::put);
                assertEquals(pass==1?view.hash():raw.hash(),index.get(key).hash());
                db.refresh();
                db.flush();
                t.drain(index::put);
                var expected=pass==2?raw:view;
                var m=index.get(key);
                assertEquals(expected.hash(),m.hash());
                assertTrue(t.live(2L));
                if (pass==0) epoch=m.epoch();
                assertTrue(epoch>0);
                assertEquals(epoch,m.epoch());
                assertArrayEquals(new byte[144],t.checkpoint(1L));
                assertArrayEquals(raw.wire(),t.restore(key).wire());
                for (int j=0;j<500 && t.request(key,m)==null;j++) Thread.sleep(5);
                assertArrayEquals(expected.wire(),t.request(key,m).wire());
            }
            if (pass==1) c.cullFarInterior=c.simplifyFarLight=false;
        }
    }

    @Test public void verifiedStartupCompactionHonorsQuotaAndPreservesAllMaps() throws Exception {
        var path=tmp.getRoot().toPath().resolve("lod_v1.mv");
        var c=new SyncConfig();
        c.minFreeDiskBytes=0;
        var dims=List.of(new LodStore.Dimension("test",-64,1520));
        var key=new SectionKey(2,-1,0,0);
        var raw=noisyRock();
        var check=new byte[144];
        Arrays.fill(check,(byte)13);
        try (var db=new LodStore(path,c,dims)) {
            var t=db.tables.get("test");
            for (int i=0;i<15;i++) {
                t.stage(Map.of(key,raw),Map.of(12L,i),true);
                t.checkpoint(0,check);
                db.flush();
            }
        }
        long before=Files.size(path);
        c.compactStoreOnStartup=true;
        c.maxStoreBytes=before+4096;
        try (var db=new LodStore(path,c,dims)) {
            assertEquals(before,db.bytes);
        }
        c.maxStoreBytes=512L<<20;
        try (var db=new LodStore(path,c,dims)) {
            assertTrue(db.bytes<before);
            var t=db.tables.get("test");
            assertEquals(14,t.previousTop(12L));
            assertTrue(t.live(12L));
            assertArrayEquals(check,t.checkpoint(0));
            assertArrayEquals(raw.wire(),t.restore(key).wire());
            var index=new HashMap<SectionKey,LodStore.Meta>();
            t.drain(index::put);
            assertEquals(FarView.project(raw,3).hash(),index.get(key).hash());
        }
        try (var files=Files.list(path.getParent())) { assertEquals(1,files.count()); }
    }
}
