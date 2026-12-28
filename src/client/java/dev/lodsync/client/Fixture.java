package dev.lodsync.client;

import dev.lodsync.Packet.Entry;
import dev.lodsync.core.*;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.client.player.LocalPlayer;

/** Player-triggered, render-only M1 probe. No native world edits or L0. */
final class Fixture {
    final SectionKey root;
    private final Map<SectionKey,Frontier.Tile> tiles=new HashMap<>();
    private final Frontier probe=new Frontier();
    private final int centerY;
    private final SectionKey left, right, leftFine, rightFine;
    int step;

    Fixture(BlockPos pos,Mapper mapper,ClientLevel level) {
        // Aligned 32-block body stays in a single 128-block vertical child.
        int y=Math.clamp(pos.getY(),level.getMinY()+16,level.getMaxY()-15);
        int base=Math.floorDiv(y,128)*128;
        centerY=Math.clamp(Math.round(y/16f)*16,base+16,base+112);
        root=SectionKey.at(4,pos.getX(),centerY,pos.getZ()+512);
        int x=root.x()*512+256, z=root.z()*512+64;
        left=SectionKey.at(3,x-1,centerY,z);
        right=SectionKey.at(3,x,centerY,z);
        leftFine=SectionKey.at(2,x-1,centerY,z);
        rightFine=SectionKey.at(2,x,centerY,z);
        int biome=mapper.getIdForBiome(level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS));
        for (var key : List.of(root,left,right,leftFine,rightFine)) {
            var block=switch (key.level()) {
                case 4 -> Blocks.GOLD_BLOCK;
                case 3 -> Blocks.EMERALD_BLOCK;
                default -> Blocks.DIAMOND_BLOCK;
            };
            long id=VoxelId.of(mapper.getIdForBlockState(block.defaultBlockState()),biome,0,15);
            long[] cells=new long[32768];
            Arrays.fill(cells,15L<<56);
            for (int i=0;i<cells.length;i++) {
                int localX=(((key.x()*32)+(i&31))<<key.level())-root.x()*512;
                int height=(key.y()*32+(i>>10))<<key.level();
                int localZ=((i>>5)&31)<<key.level();
                if (localX>=224 && localX<288 && height>=centerY-16 && height<centerY+16 && localZ>=32 && localZ<96) cells[i]=id;
            }
            tiles.put(key,new Frontier.Tile(UUID.randomUUID(),cells));
        }
    }

    private void supply(SectionKey k,int mask) {
        var tile=tiles.get(k);
        Map<Integer,UUID> expected=new HashMap<>();
        for (int i=0;i<8;i++) if ((mask&1<<i)!=0) expected.put(i,tiles.get(k.child(i)).hash());
        probe.announce(new Entry(k,tile.hash(),mask,255^mask,expected,null));
        probe.tiles.put(k,tile);
    }

    Map<SectionKey,Overlay.Target> next() {
        step++;
        switch (step) {
            case 1 -> {
                var isolated=left;
                return Map.of(isolated,new Overlay.Target(tiles.get(isolated).cells(),0));
            }
            case 2, 7 -> supply(root,0);
            case 3 -> { supply(root,(1<<left.slot())|(1<<right.slot())); supply(left,0); }
            case 4 -> supply(right,0);
            case 5 -> { supply(left,1<<leftFine.slot()); supply(leftFine,0); }
            case 6 -> { supply(right,1<<rightFine.slot()); supply(rightFine,0); }
            default -> throw new IllegalStateException();
        }
        return probe.commit();
    }

    String info(LocalPlayer player) {
        double dx=root.x()*512+256-player.getX(), dz=root.z()*512+64-player.getZ();
        double yaw=-Math.toDegrees(Math.atan2(dx,dz));
        double pitch=Math.toDegrees(Math.atan2(player.getEyeY()-centerY,Math.hypot(dx,dz)));
        String direction=new String[]{"S","SW","W","NW","N","NE","E","SE"}[Math.floorMod(Math.round(yaw/45),8)];
        return "step="+step+" center=("+(root.x()*512+256)+","+centerY+","+(root.z()*512+64)+
                String.format(Locale.ROOT,") look=%s yaw=%.1f pitch=%.1f L4 mask=",direction,yaw,pitch)+
                (probe.published.containsKey(root) ? probe.published.get(root).mask() : "absent");
    }
}
