package dev.lodsync.client;

import dev.lodsync.core.*;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import java.util.*;

final class ClientPalette {
    private final Map<String,Long> symbols = new HashMap<>();
    private final Mapper mapper;
    private final ClientLevel level;
    private int fallbacks;
    int fallbacks() { return fallbacks; }

    ClientPalette(Mapper mapper, ClientLevel level) { this.mapper=mapper; this.level=level; }

    private static <T extends Comparable<T>> BlockState with(BlockState state,Property<T> property,String value) {
        return state.setValue(property,property.getValue(value).orElseThrow());
    }

    private static BlockState parse(String s) {
        int bracket=s.indexOf('[');
        if (bracket<=0 || !s.endsWith("]")) throw new IllegalArgumentException();
        var block=BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(s.substring(0,bracket))).orElseThrow();
        BlockState state=block.defaultBlockState();
        String props=s.substring(bracket+1,s.length()-1);
        String previous="";
        if (!props.isEmpty()) for (String item : props.split(",")) {
            int eq=item.indexOf('=');
            String name=item.substring(0,eq);
            if (previous.compareTo(name)>=0) throw new IllegalArgumentException();
            previous=name;
            state=with(state,Objects.requireNonNull(block.getStateDefinition().getProperty(name)),item.substring(eq+1));
        }
        if (state.isAir()) throw new IllegalArgumentException();
        return state;
    }

    private long resolve(String name) {
        if (name.isEmpty()) return 0;
        int sep=name.indexOf('|');
        BlockState state;
        ResourceLocation biome;
        try {
            state=parse(name.substring(0,sep));
            biome=ResourceLocation.parse(name.substring(sep+1));
        } catch (RuntimeException invalid) {
            if (++fallbacks==1) org.slf4j.LoggerFactory.getLogger("voxystream")
                    .warn("LOD unknown state, using stone for {}",name,invalid);
            state=Blocks.STONE.defaultBlockState();
            biome=Biomes.PLAINS.location();
        }
        var registry=level.registryAccess().lookupOrThrow(Registries.BIOME);
        var holder=registry.get(biome).orElseGet(()->registry.getOrThrow(Biomes.PLAINS));
        return VoxelId.of(mapper.getIdForBlockState(state),mapper.getIdForBiome(holder),0,0);
    }

    long[] map(SectionCodec.Data data) {
        long[] palette=new long[data.palette().length];
        for (int i=0; i<palette.length; i++) {
            String name=data.palette()[i];
            if (symbols.size()>=65536 && !symbols.containsKey(name)) throw new IllegalArgumentException("symbol limit");
            palette[i]=symbols.computeIfAbsent(name,this::resolve);
        }
        long[] out=new long[SectionCodec.SIZE];
        // The mesher shades opaque faces with the adjacent voxel. Unknown cells
        // at a partial tile edge have no light sample. Match the absent-neighbor
        // policy without replacing real cave air or changing verified coverage.
        long unknown=level.dimensionType().hasSkyLight() ? 15L<<56 : 0;
        for (int i=0; i<out.length; i++)
            out[i]=data.known().get(i) ? palette[data.indices()[i]] | ((long)data.light()[i]<<56) : unknown;
        return out;
    }
}
