package dev.lodsync.core;

import java.io.IOException;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class CoreTest {
    @Test public void coordinates() {
        assertEquals(0x4ffffffffffffff0L,SectionKey.at(4,-1,-1,-1).packed());
        for (int l=0;l<=4;l++) {
            for (int x : new int[]{-1025,-512,-33,-32,-1,0,31,32,511,512,1025}) {
                var k = SectionKey.at(l,x,-1,-x);
                assertEquals(k,SectionKey.unpack(k.packed()));
                assertEquals(Math.floorDiv(x,1<<l),k.x()*32+SectionKey.local(l,x));
                if (l<4) assertEquals(k,k.parent().child(k.slot()));
            }
        }
        assertThrows(IllegalArgumentException.class,()->new SectionKey(4,0,8,0));
        assertThrows(IllegalArgumentException.class,()->SectionKey.unpack(1));
        assertThrows(IllegalArgumentException.class,()->SectionKey.unpack(5L<<60));
    }

    @Test public void earthHeightAndNegativeRegion() {
        var roots=new HashSet<Integer>();
        for (int y=-64; y<=1455; y++) {
            for (int l=0; l<=4; l++) {
                var k=SectionKey.at(l,-1359104,y,-640768);
                assertEquals(k,SectionKey.unpack(k.packed()));
                assertEquals(y>>l,k.y()*32+SectionKey.local(l,y));
                assertTrue(k.patchStart(-1359104>>4,y>>4,-640768>>4)<32768);
                if (l<4) assertEquals(k,k.parent().child(k.slot()));
                else roots.add(k.y());
            }
        }
        assertEquals(Set.of(-1,0,1,2),roots);
    }

    @Test public void indexAndFields() {
        for (int i=0;i<32768;i++) assertEquals(i,SectionKey.index(i&31,i>>10,i>>5&31));
        assertThrows(IndexOutOfBoundsException.class,()->SectionKey.index(32,0,0));
        long v = VoxelId.of(0xfffff,511,12,7);
        assertEquals(0xfffff,VoxelId.block(v));
        assertEquals(511,VoxelId.biome(v));
        assertEquals(12,VoxelId.blockLight(v));
        assertEquals(7,VoxelId.skyLight(v));
        assertEquals(0,VoxelId.biome(VoxelId.of(0,511,1,1)));
        assertThrows(IllegalArgumentException.class,()->VoxelId.of(1,512,0,0));
    }

    @Test public void compressedCanonicalRoundTrip() throws IOException {
        var known = new BitSet();
        known.set(0,32768);
        var data = new long[32768];
        var air = SectionCodec.encode(data,known,v->"");
        assertEquals(255,SectionCodec.decode(air.hash(),air.wire()).empty());
        known.clear(0,5000);
        for (int i=0;i<data.length;i++) data[i]=VoxelId.of(1+i%18,2,i%16,(i/31)%16);
        var blob = SectionCodec.encode(data,known,v->"state"+VoxelId.block(v));
        var decoded = SectionCodec.decode(blob.hash(),blob.wire());
        assertEquals(known,decoded.known());
        for (int i=0;i<data.length;i++) {
            assertEquals(i<5000 ? "" : "state"+(1+i%18), decoded.palette()[decoded.indices()[i]]);
            assertEquals(i<5000 ? 0 : (byte)(data[i]>>>56),decoded.light()[i]);
        }
        assertThrows(IOException.class,()->SectionCodec.decode(air.hash(),blob.wire()));
        assertThrows(IOException.class,()->SectionCodec.decode(blob.hash(),Arrays.copyOf(blob.wire(),9)));
        blob.wire()[0]=127;
        assertThrows(IOException.class,()->SectionCodec.decode(blob.hash(),blob.wire()));
    }

    @Test public void attenuationAndAlignedMips() {
        int[] opacity = {0,Mipper.opacity(1,false),Mipper.opacity(0,false),
                Mipper.opacity(0,true),Mipper.opacity(0,false),Mipper.opacity(15,false)};
        long[] v = new long[8];
        for (int i=1;i<=5;i++) v[i]=VoxelId.of(i,1,3,4);
        assertEquals(v[5],Mipper.reduce(v,2,i->opacity[i])[0]);
        v[5]=0;
        assertEquals(v[3],Mipper.reduce(v,2,i->opacity[i])[0]);
        v[3]=0;
        assertEquals(v[1],Mipper.reduce(v,2,i->opacity[i])[0]);
        v[1]=0;
        assertEquals(v[4],Mipper.reduce(v,2,i->opacity[i])[0]);
        Arrays.fill(v,0);
        v[0]=VoxelId.of(0,0,15,1);
        assertEquals(VoxelId.of(0,0,1,1),Mipper.reduce(v,2,i->0)[0]);
        var tile = new long[4096];
        tile[0]=VoxelId.of(3,1,2,3);
        for (int w=16;w>1;w/=2) tile=Mipper.reduce(tile,w,i->opacity[i]);
        assertEquals(3,VoxelId.block(tile[0]));
    }

    @Test public void ringHysteresis() {
        for (int l=2;l<=4;l++) {
            int b=8<<l, h=1<<(l-1);
            var r=new Rings(16,256);
            assertTrue(r.refine(l,b,0));
            assertTrue(r.refine(l,b+h,1));
            assertTrue(r.refine(l,b+h,20));
            assertFalse(r.refine(l,b+h,21));
            assertFalse(r.refine(l,b,22));
            assertTrue(r.refine(l,b-h,23));
        }
        assertEquals(0,Rings.distance(new SectionKey(4,-1,0,0),0,0,false),0);
        Set<Long> spiral = new HashSet<>();
        for (int x=-3;x<=3;x++) for (int z=-3;z<=3;z++)
            assertTrue(spiral.add(Rings.spiral(new SectionKey(4,x,0,z),0,0)));
    }

    @Test public void commitOnlyCompleteSiblings() {
        var gate = new Coverage();
        var a=UUID.randomUUID();
        var b=UUID.randomUUID();
        var plan=Map.of(0,a,7,b);
        assertFalse(gate.commit(129,plan,Map.of(0,a),0,true));
        assertFalse(gate.commit(129,plan,Map.of(0,a,7,a),0,true));
        assertEquals(0,gate.mask());
        assertTrue(gate.commit(129,plan,plan,0,true));
        assertFalse(gate.commit(0,Map.of(),Map.of(),0,false));
        assertEquals(129,gate.mask());
        assertTrue(gate.commit(0,Map.of(),Map.of(),0,true));
        assertTrue(gate.commit(129,plan,Map.of(0,a),128,true));
    }
}
