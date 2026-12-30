package dev.lodsync.server;

import dev.lodsync.*;
import dev.lodsync.core.*;
import org.h2.mvstore.MVStore;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.util.*;
import static org.junit.Assert.*;

public class M5Test {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static final long STONE=VoxelId.of(1,0,0,0), DIRT=VoxelId.of(2,0,0,0),
            WATER=VoxelId.of(3,7,0,0), LEAVES=VoxelId.of(4,4,0,0);
    private static long[][] hill() {
        long[][] a=new long[5][4096];
        for (int i=0;i<4;i++) Arrays.fill(a[i],DIRT);
        return a;
    }
    private static int at(int x,int y,int z) { return (y&15)*256+z*16+x; }
    private static void fold(long[][] a) { Surface.fold(a,16,STONE,id->id==1||id==2,id->id==1||id==2); }

    private static void pure(long[][] a) { Surface.foldPureShell(a,6,STONE,id->id==1||id==2); }

    @Test public void pureShellKeepsWaterBedCanopyAndLowestDiagonal() {
        var a=hill();
        for (int y=32;y<64;y++) a[y>>4][at(5,y,6)]=WATER;
        a[4][at(5,67,6)]=LEAVES;
        a[4][at(5,72,6)]=VoxelId.of(5,0,0,15); // glass
        pure(a);
        assertEquals(LEAVES,a[4][at(5,67,6)]);
        assertEquals(VoxelId.of(5,0,0,15),a[4][at(5,72,6)]);
        for (int y=0;y<64;y++) {
            assertEquals(y>=32?WATER:y>=25?DIRT:STONE,a[y>>4][at(5,y,6)]);
            assertEquals(y>=25?DIRT:STONE,a[y>>4][at(4,y,5)]);
            assertEquals(y>=57?DIRT:STONE,a[y>>4][at(3,y,5)]);
        }
    }

    @Test public void pureShellFillsLitAndDarkCavesButSkipsMissingGround() {
        var a=hill();
        for (int y=0;y<64;y++) a[y>>4][at(7,y,7)]=WATER;
        a[1][at(0,17,7)]=0;
        a[1][at(1,17,7)]=VoxelId.of(0,0,14,0);
        a[1][at(2,17,7)]=VoxelId.of(6,3,9,10);
        a[3][at(0,57,7)]=0;
        pure(a);
        for (int x=0;x<=6;x++) assertEquals(STONE,a[1][at(x,17,7)]);
        assertEquals(0,a[3][at(0,57,7)]);
        for (int y=0;y<64;y++) assertEquals(WATER,a[y>>4][at(7,y,7)]);
        var once=Arrays.stream(a).map(long[]::clone).toArray(long[][]::new);
        pure(a);
        assertTrue(Arrays.deepEquals(once,a));
    }

    @Test public void cliffsRavinesAndDeepWater() {
        var a=hill();
        for (int y=12;y<64;y++) {
            a[y>>4][at(5,y,6)]=0;
            a[y>>4][at(10,y,9)]=WATER;
        }
        a[4][at(5,67,6)]=LEAVES;
        fold(a);
        for (int y=0;y<64;y++) {
            assertEquals(DIRT,a[y>>4][at(4,y,6)]);
            assertEquals(DIRT,a[y>>4][at(10,y,8)]);
            assertEquals(y>=12?WATER:DIRT,a[y>>4][at(10,y,9)]);
            assertEquals(y>=12?0:DIRT,a[y>>4][at(5,y,6)]);
        }
        assertEquals(LEAVES,a[4][at(5,67,6)]);
        assertEquals(DIRT,a[2][at(8,47,4)]);
        assertEquals(STONE,a[2][at(8,46,4)]);
    }

    @Test public void laterallyConnectedAirAndWallsStayExact() {
        var a=hill();
        for (int x=0;x<12;x++) a[1][at(x,17,7)]=0;
        a[1][at(6,17,10)]=0;
        a[1][at(4,17,12)]=VoxelId.of(0,0,11,0);
        fold(a);
        for (int x=0;x<12;x++) {
            assertEquals(0,a[1][at(x,17,7)]);
            assertEquals(DIRT,a[1][at(x,18,7)]);
        }
        assertEquals(STONE,a[1][at(6,17,10)]);
        assertEquals(VoxelId.of(0,0,11,0),a[1][at(4,17,12)]);
        assertEquals(DIRT,a[1][at(15,17,5)]);
    }

    @Test public void unknownTintAndStatePropertiesArePreserved() {
        for (String name:List.of("water","grass_block","short_grass","fern","vine","sugar_cane","bamboo",
                "oak_leaves","cherry_leaves","lily_pad","leaf_litter","pink_petals","unknown"))
            assertFalse(VisualPalette.plain("minecraft:"+name+"[]"));
        assertFalse(VisualPalette.plain("mod:stone[]"));
        assertFalse(VisualPalette.plain("minecraft:oak_log[waterlogged=true]"));
        for (String name:List.of("stone","oak_planks","red_terracotta","ice","coal_ore","snow_block"))
            assertTrue(VisualPalette.plain("minecraft:"+name+"[]"));
        assertTrue(VisualPalette.omit("minecraft:oak_leaves","distance"));
        assertTrue(VisualPalette.omit("minecraft:oak_leaves","persistent"));
        assertFalse(VisualPalette.omit("mod:oak_leaves","distance"));
        for (String property:List.of("waterlogged","layers","level","facing","half","axis","moisture","triggered"))
            assertFalse(VisualPalette.omit("minecraft:oak_leaves",property));
        assertFalse(VisualPalette.omit("minecraft:redstone_lamp","powered"));
    }

    @Test public void constantAndSparseFramesAndBackendIdentity() throws Exception {
        var cells=new long[32768];
        var known=new BitSet();
        known.set(0,cells.length);
        for (long v:new long[]{0,STONE,VoxelId.of(1,0,12,13),VoxelId.of(0,0,0,15)}) {
            Arrays.fill(cells,v);
            var b=SectionCodec.encode(cells,known,id->"minecraft:stone[]|minecraft:plains");
            assertTrue(b.wire().length<=48);
            assertEquals(3,b.wire()[5]);
            var d=SectionCodec.decode(b.hash(),b.wire());
            assertEquals(known,d.known());
            assertEquals((byte)(v>>>56),d.light()[31234]);
            assertEquals(VoxelId.block(v)==0?255:0,d.empty());
            b.wire()[4]=1;
            assertThrows(IOException.class,()->SectionCodec.decode(b.hash(),b.wire()));
        }
        known.clear(42);
        for (int i=0;i<cells.length;i++) cells[i]=VoxelId.of(i%321,0,i&15,(i>>4)&15);
        UUID hash=null;
        for (int l:new int[]{0,3,6,9}) {
            var b=SectionCodec.encode(cells,known,v->"test"+VoxelId.block(v),l);
            if (hash!=null) assertEquals(hash,b.hash());
            hash=b.hash();
            var data=SectionCodec.decode(hash,b.wire());
            assertEquals(known,data.known());
            for (int i=0;i<cells.length;i++) assertEquals(i==42?0:(byte)(cells[i]>>>56),data.light()[i]);
        }
    }

    @Test public void separateSamplingDomainsAndV2Channels() throws Exception {
        var c=new SyncConfig();
        c.minFreeDiskBytes=0;
        var path=tmp.getRoot().toPath().resolve(LodStore.fileName(c));
        var dims=List.of(new LodStore.Dimension("overworld",-64,1520));
        try (var ignored=new LodStore(path,c,dims)) {}
        try (var db=new MVStore.Builder().fileName(path.toString()).readOnly().open()) {
            assertEquals("3",db.openMap("header").get("schemaVersion"));
            assertEquals("pureshell6-visual",db.openMap("header").get("sampling"));
        }
        assertEquals("lod_v2-pureshell6-visual.mv",LodStore.fileName(c));
        c.normalizeVisualPalette=false;
        assertEquals("pureshell6-exact",LodStore.sampling(c));
        assertThrows(IOException.class,()->new LodStore(path,c,dims));
        c.normalizeVisualPalette=true;
        c.surfaceDepth=16;
        assertThrows(IOException.class,()->new LodStore(path,c,dims));
        c.surfaceProfile="conservative";
        assertEquals("lod_v2-surface16-visual.mv",LodStore.fileName(c));
        assertThrows(IOException.class,()->new LodStore(path,c,dims));
        var legacy=path.resolveSibling(LodStore.fileName(c));
        try (var ignored=new LodStore(legacy,c,dims)) {}
        c.surfaceProfile="pure_shell";
        assertThrows(IOException.class,()->new LodStore(legacy,c,dims)); // same depth
        c.surfaceProfile="conservative";
        c.normalizeVisualPalette=false;
        assertEquals("surface16-exact",LodStore.sampling(c));
        c.surfaceMode=false;
        assertEquals("full-exact",LodStore.sampling(c));
        c.normalizeVisualPalette=true;
        assertEquals("full-visual",LodStore.sampling(c));
        assertThrows(IOException.class,()->new LodStore(path,c,dims));
        assertEquals("voxystream:up_v2",Packet.UP.id().toString());
        assertEquals("voxystream:down_v2",Packet.DOWN.id().toString());
    }

    @Test public void wideRadiusAndWholeGroupsUnderPressure() {
        var roots=new HashSet<SectionKey>();
        var index=new HashMap<SectionKey,LodStore.Meta>();
        var m=new LodStore.Meta(UUID.randomUUID(),255,0,false,1,123);
        for (int x=-17;x<17;x++) for (int z=-17;z<17;z++) {
            var k=new SectionKey(4,x,0,z);
            roots.add(k);
            index.put(k,m);
            for (int i=0;i<8;i++) index.put(k.child(i),m);
        }
        var p=StreamPlan.build(0,0,0,0,4,512,10,901,roots,index,new HashMap<>());
        assertTrue(p.size()<=901);
        int last=4,count=0;
        for (var e:p.values()) {
            assertTrue(e.key().level()<=last);
            last=e.key().level();
            if (last==4) count++;
            if (!e.children().isEmpty()) assertEquals(8,e.children().size());
            for (int i:e.children().keySet()) assertTrue(p.containsKey(e.key().child(i)));
        }
        assertTrue(count>800 && p.size()>count);
        var a=new SectionKey(2,0,0,3);
        var b=new SectionKey(2,0,0,-4);
        assertTrue(StreamPlan.priority(0,0,0).compare(a,b)<0);
        assertTrue(StreamPlan.priority(0,0,180).compare(a,b)>0);
        for (int v=3;v<=6;v++) {
            assertTrue(new Rings(v,256,10).refine(4,72,0));
            assertFalse(new Rings(v,256,0).refine(4,72,0));
        }
    }

    @Test public void optionalRootViewIsVerifiedAndNeverAuthoritative() throws Exception {
        var c=new SyncConfig();
        c.minFreeDiskBytes=0;
        var path=tmp.getRoot().toPath().resolve(LodStore.fileName(c));
        var dims=List.of(new LodStore.Dimension("test",-64,1520));
        var key=new SectionKey(4,0,0,0);
        var known=new BitSet();
        known.set(0,32768);
        var cells=new long[32768];
        var random=new Random(7);
        for (int i=0;i<cells.length;i++) cells[i]=random.nextBoolean()?STONE:DIRT;
        var source=SectionCodec.encode(cells,known,v->VoxelId.block(v)==1
                ?"minecraft:stone[]|minecraft:plains":"minecraft:dirt[]|minecraft:plains");
        var view=FarView.project(source,3);
        assertNotEquals(source.hash(),view.hash());
        try (var db=new LodStore(path,c,dims)) {
            db.tables.get("test").stage(Map.of(key,source),Map.of(),true);
        }
        for (int pass=0;pass<2;pass++) {
            try (var mv=MVStore.open(path.toString())) {
                var roots=mv.openMap("root_views/test");
                if (pass==0) assertArrayEquals(view.wire(),(byte[])roots.get(key.packed()));
                else roots.put(key.packed(),new byte[12]);
            }
            try (var db=new LodStore(path,c,dims)) {
                var t=db.tables.get("test");
                var index=new HashMap<SectionKey,LodStore.Meta>();
                t.drain(index::put);
                var m=index.get(key);
                assertEquals(source.hash(),t.restore(key).hash());
                for (int j=0;j<500 && t.request(key,m)==null;j++) Thread.sleep(5);
                assertArrayEquals(view.wire(),t.request(key,m).wire());
            }
        }
    }
}
