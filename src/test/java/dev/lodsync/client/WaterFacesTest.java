package dev.lodsync.client;

import dev.lodsync.core.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class WaterFacesTest {
    private static final long SKY=15L<<56, WATER=VoxelId.of(7,9,0,14), ROCK=VoxelId.of(2,0,0,0);
    private static long[] plane(long value) {
        long[] data=new long[32768];
        Arrays.fill(data,value);
        return data;
    }

    @Test public void acrossParentsOnlyMatchedWaterOccludes() {
        for (int l=1;l<=3;l++) for (int sign:new int[]{-1,1}) for (boolean eastWest:new boolean[]{true,false}) {
            int dx=eastWest?sign:0, dz=eastWest?0:sign;
            var key=new SectionKey(l,dx<0?-1:0,-1,dz<0?-1:0);
            assertNotEquals(key.parent(),new SectionKey(l,key.x()-dx,-1,key.z()-dz).parent());
            int i=SectionKey.index(dx<0?31:0,12,dz<0?31:0);
            int j=i+31*(dx+dz*32);
            for (long here:new long[]{SKY,WATER,ROCK}) for (long there:new long[]{SKY,WATER,ROCK}) {
                var face=plane(SKY); var center=plane(SKY); var adjacent=plane(SKY);
                center[j]=here; adjacent[i]=there;
                WaterFaces.join(face,center,adjacent,7,key,l,dx,dz);
                assertEquals(here==WATER && there==WATER ? 7 : 0,VoxelId.block(face[i]));
                assertEquals(here!=SKY && there==WATER ? 14 : 15,VoxelId.skyLight(face[i]));
                assertEquals(here,center[j]);
                assertEquals(there,adjacent[i]);
            }
        }
    }

    @Test public void signedAncestorCoordinatesAndPartialCoverage() {
        var key=new SectionKey(1,-3,-1,-2);
        for (int shift=1;shift<=3;shift++) {
            var face=plane(SKY); var adjacent=plane(ROCK); var center=plane(WATER);
            adjacent[SectionKey.index((-65>>shift)&31,(-12>>shift)&31,(-56>>shift)&31)]=VoxelId.of(7,8,0,3);
            WaterFaces.join(face,center,adjacent,7,key,1+shift,-1,0);
            assertEquals(7,VoxelId.block(face[SectionKey.index(31,20,8)]));
            assertEquals(SKY,face[SectionKey.index(31,20,7)]);
            assertEquals(SKY,face[SectionKey.index(30,20,8)]);
            assertEquals(1<<(2*shift),Arrays.stream(face).filter(v->v!=SKY).count());
        }
    }

    @Test public void latePeerReplacementWithdrawalAndCoarseRemesh() {
        var k=new SectionKey(1,-2,0,0);
        var first=new Object(); var second=new Object();
        Map<Long,Object> empty=Map.of(), parent=Map.of(k.parent().packed(),first);
        var newer=Map.of(k.parent().packed(),second);
        var peer=Map.of(k.parent().packed(),second,k.packed(),first);
        assertNull(WaterFaces.resolve(empty,k));
        assertTrue(WaterFaces.changed(empty,parent,k));
        assertTrue(WaterFaces.changed(parent,newer,k));
        assertTrue(WaterFaces.changed(newer,peer,k));
        assertTrue(WaterFaces.changed(peer,Map.of(k.packed(),second),k));
        assertTrue(WaterFaces.changed(peer,newer,k));
        assertFalse(WaterFaces.changed(peer,Map.of(k.packed(),first),k));
        assertSame(first,WaterFaces.resolve(peer,k));
    }
}
