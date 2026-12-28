package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.*;
import net.minecraft.SharedConstants;
import net.minecraft.core.*;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class PyramidTest {
    @org.junit.BeforeClass public static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test public void groupQueuedColumnsByL1WithoutInventingNeighbors() {
        var queue=new DimensionCache();
        var a=new ChunkPos(-4,-4);
        var b=new ChunkPos(0,-4);
        var c=new ChunkPos(-1,-1);
        queue.mark(a);
        queue.mark(b);
        queue.mark(c);
        queue.mark(c);
        assertEquals(a,queue.pollColumn());
        assertEquals(c,queue.pollColumn());
        assertEquals(b,queue.pollColumn());
        assertNull(queue.pollColumn());
    }

    static List<Pyramid.Snapshot> cliff(int cx,int top) {
        var biome=Holder.Reference.createStandAlone(new HolderOwner<Biome>(){},Biomes.PLAINS);
        var ids=new IdMapper<Holder<Biome>>();
        ids.add(biome);
        var column=new ArrayList<Pyramid.Snapshot>();
        for (int sy=0;sy<4;sy++) {
            var section=new LevelChunkSection(
                    new PalettedContainer<>(Blocks.AIR.defaultBlockState(),Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)),
                    new PalettedContainer<>(biome,Strategy.createForBiomes(ids)));
            for (int y=0;y<16;y++) for (int z=0;z<16;z++) for (int x=0;x<16;x++) {
                int h=sy*16+y;
                if (h>top || (cx==0 && x>=8 && h>=20 && h<24)) continue;
                section.setBlockState(x,y,z,Blocks.PODZOL.defaultBlockState());
            }
            column.add(new Pyramid.Snapshot(SectionPos.of(cx,sy,0),section,null,null));
        }
        return column;
    }

    @Test public void independentlySampledCliffIsSolidAndOrderIndependent() throws Exception {
        var high=cliff(0,63);
        var low=cliff(1,15);
        var forward=new Pyramid();
        forward.apply(high);
        var a=forward.apply(low).changed();
        var reverse=new Pyramid();
        reverse.apply(low);
        var b=reverse.apply(high).changed();
        assertTrue(forward.apply(high).changed().isEmpty());
        assertEquals(4,a.size());
        for (int l=1;l<=4;l++) {
            var key=new SectionKey(l,0,0,0);
            var blob=a.get(key);
            assertEquals(blob.hash(),b.get(key).hash());
            var d=SectionCodec.decode(blob.hash(),blob.wire());
            for (int x:new int[]{15,16}) for (int z=0;z<16;z+=1<<l) for (int y=0;y<64;y+=1<<l) {
                int i=SectionKey.index(x>>l,y>>l,z>>l);
                assertTrue(d.known().get(i));
                assertEquals(x==16 && y>=16,d.indices()[i]==0);
                if (l==1 && x==15 && y==20) {
                    assertEquals("minecraft:stone[]|minecraft:plains",d.palette()[d.indices()[i]]);
                    assertEquals(0,d.light()[i]);
                }
            }
        }
    }

    @Test public void fullAndNonOverworldKeepCliffCave() throws Exception {
        var high=cliff(0,63);
        var cfg=new SyncConfig();
        var outside=new Pyramid(null,64,false,cfg);
        cfg.surfaceMode=false;
        var full=new Pyramid(null,64,true,cfg);
        cfg.surfaceMode=true;
        cfg.surfaceProfile="conservative";
        cfg.surfaceDepth=16;
        var conservative=new Pyramid(null,64,true,cfg);
        for (var pyramid:List.of(outside,full,conservative)) {
            var blob=pyramid.apply(high).changed().get(new SectionKey(1,0,0,0));
            var d=SectionCodec.decode(blob.hash(),blob.wire());
            assertEquals(0,d.indices()[SectionKey.index(7,10,0)]);
            assertTrue(d.palette()[d.indices()[SectionKey.index(7,2,0)]].startsWith("minecraft:podzol["));
        }
    }

    @Test public void highestEarthBlock() throws Exception {
        var biome=Holder.Reference.createStandAlone(new HolderOwner<Biome>(){},Biomes.PLAINS);
        var ids=new IdMapper<Holder<Biome>>();
        ids.add(biome);
        var section=new LevelChunkSection(
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(),Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)),
                new PalettedContainer<>(biome,Strategy.createForBiomes(ids)));
        section.setBlockState(0,15,0,Blocks.SNOW_BLOCK.defaultBlockState());
        int x=-1359104,z=-640768;
        var pos=SectionPos.of(x>>4,90,z>>4);
        var result=new Pyramid().apply(List.of(new Pyramid.Snapshot(pos,section,null,new DataLayer(15))));
        for (int l=1;l<=4;l++) {
            var k=SectionKey.at(l,x,1455,z);
            var blob=result.changed().get(k);
            var data=SectionCodec.decode(blob.hash(),blob.wire());
            int index=SectionKey.index(SectionKey.local(l,x),SectionKey.local(l,1455),SectionKey.local(l,z));
            assertTrue(data.known().get(index));
            assertTrue(data.palette()[data.indices()[index]].startsWith("minecraft:snow_block["));
        }
    }

    @Test public void negativeTileAndDeletion() throws Exception {
        var biome=Holder.Reference.createStandAlone(new HolderOwner<Biome>(){},Biomes.PLAINS);
        var ids=new IdMapper<Holder<Biome>>();
        ids.add(biome);
        var section=new LevelChunkSection(
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(),Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)),
                new PalettedContainer<>(biome,Strategy.createForBiomes(ids)));
        section.setBlockState(15,15,15,Blocks.OAK_LEAVES.defaultBlockState());
        var position=SectionPos.of(-1,-1,-1);
        var pyramid=new Pyramid();
        var snapshot=new Pyramid.Snapshot(position,section.copy(),new DataLayer(5),new DataLayer(13));
        section.setBlockState(15,15,15,Blocks.AIR.defaultBlockState());
        var result=pyramid.apply(List.of(snapshot));
        assertEquals(1,result.l0());
        assertEquals(4,result.changed().size());
        assertTrue(pyramid.apply(List.of(snapshot)).changed().isEmpty());
        var cleared=pyramid.apply(List.of(new Pyramid.Snapshot(position,section.copy(),null,null)));
        for (int l=1;l<=4;l++) {
            var key=SectionKey.at(l,-1,-1,-1);
            var blob=result.changed().get(key);
            var data=SectionCodec.decode(blob.hash(),blob.wire());
            assertEquals(128,data.visible());
            assertEquals(4096>>(l*3),data.known().cardinality());
            assertTrue(data.palette()[data.indices()[32767]].startsWith("minecraft:oak_leaves["));
            assertEquals(0x5d,data.light()[32767]);
            var deleted=cleared.changed().get(key);
            assertEquals(0,deleted.visible());
            assertNotEquals(blob.hash(),deleted.hash());
        }
    }
}
