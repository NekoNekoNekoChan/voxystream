package dev.lodsync.server;

import dev.lodsync.SyncConfig;
import dev.lodsync.core.SectionCodec;
import dev.lodsync.core.SectionCodec.*;
import dev.lodsync.core.VoxelId;

import java.io.IOException;
import java.util.Set;

/** Pure projection from verified canonical data. Never used as input to a mip or paste. */
final class FarView {
    private FarView() {}
    // Deliberately narrower than Mipper.opacity (which also promotes leaves).
    // Only explicitly listed vanilla full cubes. Unknown, modded, lit and fluid states fail closed.
    private static final Set<String> ROCK=Set.of(
            "stone","deepslate","andesite","granite","diorite","tuff","bedrock","dirt","rooted_dirt",
            "clay","gravel","sand","red_sand","sandstone","red_sandstone","snow_block","calcite",
            "dripstone_block","smooth_basalt","moss_block","netherrack","end_stone","terracotta",
            "coal_ore","iron_ore","copper_ore","gold_ore","diamond_ore","lapis_ore","emerald_ore",
            "deepslate_coal_ore","deepslate_iron_ore","deepslate_copper_ore","deepslate_gold_ore",
            "deepslate_diamond_ore","deepslate_lapis_ore","deepslate_emerald_ore");

    static boolean opaque(String symbol) {
        if (!symbol.startsWith("minecraft:")) return false;
        int end=symbol.indexOf('[');
        if (end<10) return false;
        String block=symbol.substring(10,end);
        if (block.equals("deepslate"))
            return symbol.startsWith("[axis=y]|",end) || symbol.startsWith("[axis=x]|",end)
                    || symbol.startsWith("[axis=z]|",end);
        return symbol.startsWith("[]|",end) && ROCK.contains(block);
    }

    static int signature(SyncConfig c) {
        return profile(1,c) | profile(2,c)<<2;
    }

    static int profile(int level,SyncConfig config) {
        return level<1 || level==1 && !config.cullInteriorAllLevels ? 0 : (config.cullFarInterior?1:0) | (config.simplifyFarLight?2:0);
    }

    private static int quantize(int light) {
        // Preserve darkness, full brightness and every nonzero sample (round up by at most one).
        return light==0 ? 0 : light|1;
    }

    static Blob project(Blob source,int profile) throws IOException {
        return project(source,profile,true);
    }

    // A cold read must recreate the indexed content even if the encoder level has changed.
    static Blob project(Blob source,int profile,boolean selectSmaller) throws IOException {
        if (profile==0 || source.visible()==0) return source;
        var d=SectionCodec.decode(source.hash(),source.wire());
        boolean[] material=new boolean[d.palette().length];
        for (int j=0;j<material.length;j++) material[j]=opaque(d.palette()[j]);
        int[] frequency=new int[material.length];
        boolean[] solid=new boolean[SectionCodec.SIZE];
        boolean[] air=new boolean[SectionCodec.SIZE];
        for (int i=d.known().nextSetBit(0);i>=0;i=d.known().nextSetBit(i+1)) {
            solid[i]=material[d.indices()[i]];
            if (solid[i]) frequency[d.indices()[i]]++;
            air[i]=d.palette()[d.indices()[i]].isEmpty();
        }
        // Discard interior material/biome detail, but keep a single solid occupancy
        // symbol. Carving air here creates back faces visible through local LOD joins.
        int fill=0;
        for (int j=1;j<frequency.length;j++) if (frequency[j]>frequency[fill]) fill=j;
        long[] cells=new long[SectionCodec.SIZE];
        boolean changed=false;
        for (int i=0;i<cells.length;i++) {
            int id=d.indices()[i];
            int light=d.light()[i]&255;
            // Classify on the immutable input, never on previously erased cells.
            int x=i&31,z=i>>5&31,y=i>>10;
            boolean inside=x>0 && x<31 && z>0 && z<31 && y>0 && y<31;
            // Air used to shade any face (including water, foliage and unknown edges) stays exact.
            if ((profile&2)!=0 && inside && air[i] && air[i-1] && air[i+1] && air[i-32]
                    && air[i+32] && air[i-1024] && air[i+1024]) {
                int reduced=(light&0xf0) | quantize(light&15);
                changed|=light!=reduced;
                light=reduced;
            }
            if (inside && solid[i] && solid[i-1] && solid[i+1] && solid[i-32] && solid[i+32] && solid[i-1024] && solid[i+1024]) {
                if ((profile&2)!=0 && light!=0) {
                    light=0;
                    changed=true;
                }
                if ((profile&1)!=0) {
                    changed|=id!=fill;
                    id=fill;
                }
            }
            cells[i]=VoxelId.of(d.palette()[id].isEmpty()?0:id+1,0,light>>4,light&15);
        }
        if (!changed) return source;
        Blob view;
        try {
            view=SectionCodec.encode(cells,d.known(),v->d.palette()[VoxelId.block(v)-1]);
        } catch (IOException tooLarge) {
            return source;
        }
        // No occupancy bit is allowed to change.
        if (view.visible()!=source.visible() || view.empty()!=source.empty())
            throw new IOException("far projection changed coverage");
        return !selectSmaller || view.wire().length<=source.wire().length ? view : source;
    }
}
