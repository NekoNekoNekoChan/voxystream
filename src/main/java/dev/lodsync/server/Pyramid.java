package dev.lodsync.server;

import dev.lodsync.SyncConfig;

import dev.lodsync.core.*;
import dev.lodsync.core.SectionCodec.Blob;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;
import java.util.concurrent.Executor;

/** Single writer. Mutable sections never escape to the game thread. */
final class Pyramid {
    record Snapshot(SectionPos pos, LevelChunkSection blocks, DataLayer block, DataLayer sky) {}
    record Result(Map<SectionKey,Blob> changed, Set<SectionKey> removed, int l0, int errors) {}
    private record State(String name, int opacity, boolean plain, boolean rock, boolean ground) {
        State(String name,int opacity) {
            this(name,opacity,VisualPalette.plain(name),FarView.opaque(name+"|"),
                    FarView.opaque(name+"|") || name.startsWith("minecraft:grass_block["));
        }
    }
    private record Grid(long[] cells, BitSet known) {
        Grid() { this(new long[SectionCodec.SIZE], new BitSet(SectionCodec.SIZE)); }

        boolean paste(SectionKey key, SectionPos pos, long[] tile, int width) {
            boolean changed=false;
            int origin = key.patchStart(pos.x(), pos.y(), pos.z());
            for (int y=0; y<width; y++) for (int z=0; z<width; z++) {
                int row = origin + y*1024 + z*32;
                int from=(y*width+z)*width;
                if (known.get(row) && Arrays.equals(cells,row,row+width,tile,from,from+width)) continue;
                changed=true;
                System.arraycopy(tile, from, cells, row, width);
                known.set(row, row+width);
            }
            return changed;
        }
    }

    private final Map<BlockState,Integer> ids = new IdentityHashMap<>();
    private final List<State> states = new ArrayList<>(List.of(new State("minecraft:air",0)));
    private final List<String> biomes = new ArrayList<>();
    private final LinkedHashMap<SectionKey,Grid> hot = new LinkedHashMap<>(128,.75f,true);
    private final LinkedHashMap<SectionKey,Grid> grids = new LinkedHashMap<>(128,.75f,true);
    private final Map<String,Integer> stateNames=new HashMap<>();
    private final LodStore.Table table;
    private final int limit,coarseLimit,l0Limit;
    private final boolean normalize, surface, pureShell;
    private final int depth;
    private final Executor analysis;
    volatile int gridCount;

    Pyramid() { this(null,SyncConfig.get().hotGridLimit); }
    Pyramid(LodStore.Table table,int limit) { this(table,limit,true); }
    Pyramid(LodStore.Table table,int limit,boolean overworld) {
        this(table,limit,overworld,SyncConfig.get());
    }
    Pyramid(LodStore.Table table,int limit,boolean overworld,SyncConfig cfg) {
        this(table,limit,overworld,cfg,Runnable::run);
    }
    Pyramid(LodStore.Table table,int limit,boolean overworld,SyncConfig cfg,Executor analysis) {
        this.analysis=analysis;
        this.table=table;
        this.limit=limit;
        coarseLimit=cfg.coarseCacheLimit;
        l0Limit=cfg.l0HotLimit;
        normalize=cfg.normalizeVisualPalette;
        surface=overworld && cfg.surfaceMode;
        pureShell=surface && cfg.pureShell();
        depth=cfg.surfaceDepth;
    }

    private int biomeId(String name) {
        int id=biomes.indexOf(name);
        if (id>=0) return id;
        if (biomes.size()>=512) throw new IllegalStateException("biome limit");
        biomes.add(name);
        return biomes.size()-1;
    }

    // Restored cells are already mipped. Only new 16³ patches pass through
    // reduce(), so a material needs its opacity only when first sampled live.
    private Grid restore(SectionKey key) {
        Blob blob=table==null?null:table.restore(key);
        if (blob==null) return new Grid();
        try {
            var d=SectionCodec.decode(blob.hash(),blob.wire());
            long[] lut=new long[d.palette().length];
            for (int i=0;i<lut.length;i++) {
                String entry=d.palette()[i];
                if (entry.isEmpty()) continue;
                int split=entry.lastIndexOf('|');
                int id=stateNames.computeIfAbsent(entry.substring(0,split),name->{
                    states.add(new State(name,0));
                    return states.size()-1;
                });
                lut[i]=VoxelId.of(id,biomeId(entry.substring(split+1)),0,0);
            }
            long[] cells=new long[SectionCodec.SIZE];
            for (int i=0;i<cells.length;i++) cells[i]=lut[d.indices()[i]] | (long)d.light()[i]<<56;
            return new Grid(cells,d.known());
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private final LinkedHashMap<Long,Set<SectionKey>> roots = new LinkedHashMap<>(32,.75f,true);

    private static <T extends Comparable<T>> String property(BlockState state, Property<T> p) {
        return p.getName()+"="+p.getName(state.getValue(p));
    }

    // Match the experiment's block whitelist and raw attenuation, before Mipper promotes leaves.
    private static boolean pureGround(String block,int dampening) {
        return dampening>=15 && (FarView.opaque(block+"[]|") || block.matches(
                "minecraft:(deepslate|grass_block|podzol|mycelium|coarse_dirt|mud|packed_mud|packed_ice|blue_ice|"+
                ".*_terracotta|.*_sandstone|basalt|blackstone|magma_block|obsidian|infested_.*)"));
    }

    private int addState(BlockState state) {
        var props = new StringJoiner(",", "[", "]");
        String block=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        state.getProperties().stream().filter(p->!normalize || !VisualPalette.omit(block,p.getName()))
                .map(p -> property(state,p)).sorted().forEach(props::add);
        String name=block+props;
        int id=stateNames.computeIfAbsent(name,k->states.size());
        int dampening=state.getLightDampening();
        int opacity=Mipper.opacity(dampening,state.getBlock() instanceof LeavesBlock);
        State value=pureShell ? new State(name,opacity,VisualPalette.plain(name),false,pureGround(block,dampening))
                : new State(name,opacity);
        if (id==states.size()) states.add(value);
        else states.set(id,value);
        return id;
    }

    private String symbol(long v) {
        return states.get(VoxelId.block(v)).name + "|" + biomes.get(VoxelId.biome(v));
    }

    // Discover distinct palette entries on detached sections. Only the writer
    // assigns IDs, in input order, before any worker is allowed to use them.
    private record Input(Snapshot snapshot,int[] biome) {}
    private record Symbols(List<BlockState> states,List<String[]> biomes) {}
    private static Symbols inspect(List<Snapshot> column) {
        var blocks=new LinkedHashSet<BlockState>();
        var names=new IdentityHashMap<Holder<Biome>,String>();
        var biomes=new ArrayList<String[]>(column.size());
        for (var s:column) {
            if (s.blocks.hasOnlyAir()) {
                biomes.add(null);
                continue;
            }
            s.blocks.getStates().getAll(blocks::add);
            String[] local=new String[64];
            for (int q=0;q<64;q++) {
                var holder=s.blocks.getNoiseBiome(q&3,q>>4,q>>2&3);
                local[q]=names.computeIfAbsent(holder,h->h.unwrapKey()
                        .map(k->k.identifier().toString()).orElse("minecraft:plains"));
            }
            biomes.add(local);
        }
        return new Symbols(List.copyOf(blocks),biomes);
    }

    private List<Input> register(List<Snapshot> column,Symbols symbols) {
        for (var state:symbols.states) if (!state.isAir()) ids.computeIfAbsent(state,this::addState);
        var inputs=new ArrayList<Input>(column.size());
        for (int i=0;i<column.size();i++) {
            var names=symbols.biomes.get(i);
            int[] local=new int[64];
            if (names!=null) for (int q=0;q<64;q++) local[q]=biomeId(names[q]);
            inputs.add(new Input(column.get(i),local));
        }
        return inputs;
    }

    private long[] voxelize(Input input,int plains) {
        long[] data=new long[4096];
        var s=input.snapshot;
        var section=s.blocks;
        int[] biome=input.biome;
        for (int i=0; i<data.length; i++) {
            int x=i&15, y=i>>8, z=i>>4&15;
            var state = section.getBlockState(x,y,z);
            int id = state.isAir() ? 0 : ids.get(state);
            data[i] = VoxelId.of(id,normalize && states.get(id).plain?plains:biome[(y>>2)*16+(z>>2)*4+(x>>2)],
                    s.block == null ? 0 : s.block.get(x,y,z), s.sky == null ? 0 : s.sky.get(x,y,z));
        }
        return data;
    }

    private record Patch(SectionPos pos,long[][] levels) {}
    private List<Patch> prepare(List<Input> inputs,int plains,long fill) {
        long[][] tiles=new long[inputs.size()][];
        for (int i=0;i<tiles.length;i++) tiles[i]=voxelize(inputs.get(i),plains);
        if (surface && tiles.length>1) {
            if (pureShell) Surface.foldPureShell(tiles,depth,fill,id->states.get(id).ground);
            else Surface.fold(tiles,depth,fill,id->states.get(id).rock,id->states.get(id).ground);
        }
        var patches=new ArrayList<Patch>(tiles.length);
        for (int i=0;i<tiles.length;i++) {
            long[][] levels=new long[5][];
            levels[0]=tiles[i];
            for (int l=0;l<4;l++) levels[l+1]=Mipper.reduce(levels[l],16>>l,id->states.get(id).opacity);
            patches.add(new Patch(inputs.get(i).snapshot.pos,levels));
        }
        return patches;
    }

    private record Encode(SectionKey key,Grid grid) {}
    private Blob encode(Encode input) {
        try { return SectionCodec.encode(input.grid.cells,input.grid.known,this::symbol); }
        catch (IOException oversized) { return null; }
    }

    Result apply(List<Snapshot> batch) {
        var touched=new LinkedHashSet<SectionKey>();
        int plains=normalize || surface ? biomeId("minecraft:plains") : 0;
        long fill=surface ? VoxelId.of(ids.computeIfAbsent(Blocks.STONE.defaultBlockState(),this::addState),plains,0,0) : 0;
        // Bound temporary L0 arrays even for tall dimensions and large live batches.
        for (int first=0;first<batch.size();) {
            var columns=new ArrayList<List<Snapshot>>();
            while (first<batch.size() && columns.size()<16) {
                SectionPos base=batch.get(first).pos;
                int last=first+1;
                while (last<batch.size()) {
                    var p=batch.get(last).pos;
                    if (p.x()!=base.x() || p.z()!=base.z() || p.y()!=base.y()+last-first) break;
                    last++;
                }
                columns.add(List.copyOf(batch.subList(first,last)));
                first=last;
            }
            var symbols=Background.map(analysis,columns,Pyramid::inspect);
            var registered=new ArrayList<List<Input>>(columns.size());
            for (int i=0;i<columns.size();i++) registered.add(register(columns.get(i),symbols.get(i)));
            for (var column:Background.map(analysis,registered,c->prepare(c,plains,fill)))
                for (var patch:column) paste(patch.pos,patch.levels,touched);
        }
        // Drop whole horizontal trees so a retained parent never references an evicted sibling.
        var removed = new HashSet<SectionKey>();
        while (grids.size()>coarseLimit && roots.size()>1) {
            for (var key : roots.pollFirstEntry().getValue()) {
                grids.remove(key);
                touched.remove(key);
                removed.add(key);
            }
        }
        Map<SectionKey,Blob> changed = new HashMap<>();
        int errors = 0;
        // Access-order LRU lookups must also happen on the writer.
        var inputs=touched.stream().map(k->new Encode(k,grids.get(k))).toList();
        var blobs=Background.map(analysis,inputs,this::encode);
        for (int i=0;i<blobs.size();i++) {
            var key=inputs.get(i).key;
            var blob=blobs.get(i);
            if (blob!=null) changed.put(key,blob);
            else { removed.add(key); errors++; }
        }
        if (table!=null) {
            if (errors>0) throw new IllegalStateException("unable to encode complete LOD transaction");
            while (grids.size()>limit) grids.pollFirstEntry();
        }
        gridCount=grids.size();
        return new Result(changed,removed,hot.size(),errors);
    }

    private void paste(SectionPos pos,long[][] levels,Set<SectionKey> touched) {
        long column = ((long)(pos.x()>>5)<<32) | Integer.toUnsignedLong(pos.z()>>5);
        var tree = table!=null ? null : roots.computeIfAbsent(column,k->new HashSet<>());
        for (int l=0; l<=4; l++) {
            var key = SectionKey.at(l,pos.x()*16,pos.y()*16,pos.z()*16);
            var grid = l==0 ? hot.computeIfAbsent(key,k->new Grid()) : grids.computeIfAbsent(key,this::restore);
            boolean changed=grid.paste(key,pos,levels[l],16>>l);
            if (l>0) {
                if (tree!=null) tree.add(key);
                if (changed) touched.add(key);
            }
        }
        if (hot.size()>l0Limit) hot.pollFirstEntry();
    }
}
