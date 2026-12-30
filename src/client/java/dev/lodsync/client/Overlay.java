package dev.lodsync.client;

import dev.lodsync.client.mixin.*;
import dev.lodsync.core.*;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/** One owner per renderer. Only untracked snapshots enter the render read path. */
public final class Overlay {
    record Target(long[] data, int mask) {}
    private static final class View {
        final WorldSection section;
        final Target target;
        volatile boolean ready;
        View(WorldSection section, Target target) { this.section=section; this.target=target; }
    }
    private static volatile Overlay active;
    private final WorldEngine world;
    private final int water;
    private final ThreadLocal<Map<Long,View>> baking = new ThreadLocal<>();
    private final AsyncNodeManager nodes;
    private volatile Map<Long,View> views = Map.of();
    private record Build(WorldSection source, View[] faces) {}
    private final Map<BuiltSection,Build> results = Collections.synchronizedMap(new WeakHashMap<>());
    private final Set<WorldSection> synthetic = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final LongAdder reads = new LongAdder(), meshes = new LongAdder(), stale = new LongAdder();
    private final LinkedHashMap<SectionPos,long[]> incoming = new LinkedHashMap<>();
    private final LinkedHashSet<SectionPos> local = new LinkedHashSet<>();
    private final Map<SectionKey,Map<Integer,long[]>> patches = new HashMap<>();
    private final Set<SectionKey> dirty = new HashSet<>();
    private final Set<View> waiting = new HashSet<>();
    private static final int[][] DIRECTIONS={{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};

    Overlay(VoxyRenderSystem renderer) {
        world = renderer.getEngine();
        water = world.getMapper().getIdForBlockState(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
        nodes = ((RendererAccess)(Object)renderer).lodsync$nodes();
        active = this;
    }

    public static boolean enabled() { return active!=null || TreeProbe.running(); }
    public static boolean managed(long key) {
        Overlay o = active;
        return o!=null && o.views.containsKey(key);
    }
    public static boolean ready(long key) {
        Overlay o = active;
        View v = o==null ? null : o.views.get(key);
        return v!=null && v.ready;
    }

    public static WorldSection acquire(WorldEngine world,long key) {
        Overlay o = active;
        if (o==null || o.world!=world) return null;
        while (true) {
            View v = o.views.get(key);
            if (v==null) return null;
            if (v.section.tryAcquire()) {
                o.reads.increment();
                return v.section;
            }
        }
    }

    public static WorldSection neighbor(WorldEngine world,int l,int x,int y,int z,WorldSection center) {
        Overlay o=active;
        if (o==null || o.world!=world) return world.acquire(l,x,y,z);
        var snapshot=o.baking.get();
        if (snapshot==null || !snapshot.containsKey(center.key)) return world.acquire(l,x,y,z);
        var key=new SectionKey(l,x,y,z);
        boolean horizontal=y==center.y;
        View view=horizontal ? WaterFaces.resolve(snapshot,key) : snapshot.get(key.packed());
        WorldSection peer=view==null ? null : view.section;
        if (peer!=null && !peer.tryAcquire()) peer=null; // withdrawn, rejected by current()
        if (peer!=null) {
            o.reads.increment();
            // Only siblings and roots share the original opaque culling policy.
            if (peer.lvl==l && peer.getNonEmptyChildren()==0 &&
                    (l==4 || key.parent().equals(SectionKey.unpack(center.key).parent()))) return peer;
        }
        try {
            var air=WorldSection._createRawUntrackedUnsafeSection(l,x,y,z);
            air.acquire();
            var data=air._unsafeGetRawDataArray();
            Arrays.fill(data,15L<<56);
            if (horizontal && peer!=null)
                WaterFaces.join(data,center._unsafeGetRawDataArray(),peer._unsafeGetRawDataArray(),
                        o.water,key,peer.lvl,x-center.x,z-center.z);
            return air;
        } finally {
            if (peer!=null) peer.release();
        }
    }

    public static byte mask(AsyncNodeManager owner,long key,byte original) {
        Overlay o = active;
        View v = o==null || o.nodes!=owner ? null : o.views.get(key);
        return v==null ? original : v.section.getNonEmptyChildren();
    }

    private static View[] faces(Map<Long,View> snapshot,WorldSection center) {
        View[] result=new View[6];
        for (int i=0; i<6; i++) {
            var d=DIRECTIONS[i];
            var key=new SectionKey(center.lvl,center.x+d[0],center.y+d[1],center.z+d[2]);
            result[i]=d[1]==0 ? WaterFaces.resolve(snapshot,key) : snapshot.get(key.packed());
        }
        return result;
    }

    // Mesh workers may retain a previous section across a model bake retry.
    // Only use the current generation, and reject late results again at upload.
    public static BuiltSection generate(WorldEngine world,RenderDataFactory factory,WorldSection held) {
        Overlay o=active;
        if (o==null || o.world!=world) return factory.generateMesh(held);
        var snapshot=o.views;
        var v=snapshot.get(held.key);
        if (v==null) {
            if (!o.synthetic.contains(held)) return factory.generateMesh(held);
            // A withdrawn view can still be held by a retry. Re-read only native data.
            var fallback=world.acquireIfExists(held.key);
            if (fallback==null) return BuiltSection.empty(held.key);
            try { return factory.generateMesh(fallback); }
            finally { fallback.release(); }
        }
        boolean acquired=v.section.tryAcquire();
        WorldSection source=acquired ? v.section : held;
        try {
            o.baking.set(snapshot);
            var built=factory.generateMesh(source);
            o.results.put(built,new Build(source,faces(snapshot,source)));
            return built;
        } finally {
            o.baking.remove();
            if (acquired) source.release();
        }
    }

    public static boolean current(AsyncNodeManager owner,BuiltSection mesh) {
        Overlay o = active;
        if (o==null || o.nodes!=owner) return true;
        var snapshot=o.views;
        View v = snapshot.get(mesh.position);
        var job=o.results.get(mesh);
        if (v==null) return job==null;
        if (job!=null && job.source==v.section && Arrays.equals(job.faces,faces(snapshot,v.section))) return true;
        o.stale.increment();
        if (v.section.tryAcquire()) {
            try { owner.worldEvent(v.section,WorldEngine.UPDATE_TYPE_BLOCK_BIT,0); }
            finally { v.section.release(); }
        }
        return false;
    }

    public static boolean acknowledge(BuiltSection mesh) {
        Overlay o = active;
        if (o==null) return false;
        View v = o.views.get(mesh.position);
        var job=o.results.remove(mesh);
        if (v==null || job==null || job.source!=v.section) return false;
        v.ready=true;
        o.meshes.increment();
        return true;
    }

    public static void ingest(WorldEngine world,VoxelizedSection input) {
        Overlay o = active;
        if (o==null || o.world!=world) return;
        // Ingest reuses its scratch array immediately. Keep just the four coarse patches.
        var pos = SectionPos.of(input.x,input.y,input.z);
        synchronized (o.incoming) {
            o.incoming.put(pos,Arrays.copyOfRange(input.section,4096,4681));
            if (o.incoming.size()>2048) o.incoming.pollFirstEntry();
        }
    }

    private void patch(SectionPos p,long[] data) {
        int offset=0;
        for (int l=1; l<=4; l++) {
            var key = SectionKey.at(l,p.x()*16,p.y()*16,p.z()*16);
            int start=key.patchStart(p.x(),p.y(),p.z());
            int count=4096>>(3*l);
            if (data!=null) {
                patches.computeIfAbsent(key,k->new HashMap<>()).put(start,Arrays.copyOfRange(data,offset,offset+count));
            } else {
                var tiles = patches.get(key);
                if (tiles!=null) {
                    tiles.remove(start);
                    if (tiles.isEmpty()) patches.remove(key);
                }
            }
            offset+=count;
            dirty.add(key);
        }
    }

    void unload(ChunkPos pos) {
        synchronized (incoming) { incoming.keySet().removeIf(p->p.x()==pos.x() && p.z()==pos.z()); }
        local.removeIf(p->{
            if (p.x()!=pos.x() || p.z()!=pos.z()) return false;
            patch(p,null);
            return true;
        });
    }

    boolean updates(net.minecraft.client.multiplayer.ClientLevel level) {
        synchronized (incoming) {
            for (int i=0; i<256 && !incoming.isEmpty(); i++) {
                var e=incoming.pollFirstEntry();
                if (!level.hasChunk(e.getKey().x(),e.getKey().z())) continue;
                local.addLast(e.getKey());
                patch(e.getKey(),e.getValue());
                if (local.size()>32768) patch(local.removeFirst(),null);
            }
        }
        return !dirty.isEmpty() || waiting.stream().anyMatch(v->v.ready);
    }

    private View build(SectionKey key,Target target) {
        var section = WorldSection._createRawUntrackedUnsafeSection(key.level(),key.x(),key.y(),key.z());
        section.acquire();
        synthetic.add(section);
        var data=section._unsafeGetRawDataArray();
        System.arraycopy(target.data,0,data,0,data.length);
        int width=16>>key.level();
        var tiles=patches.get(key);
        if (tiles!=null) tiles.forEach((start,tile)->{
            for (int y=0; y<width; y++) for (int z=0; z<width; z++)
                System.arraycopy(tile,(y*width+z)*width,data,start+1024*y+32*z,width);
        });
        int mask=target.mask;
        if (mask!=0 && tiles!=null) {
            // Local ingest can reveal a previously unknown octant. Keep the
            // composite parent until a complete replacement covers it too.
            for (int i=0; i<data.length; i++) {
                int slot=(i>>4&1)|(i>>8&2)|(i>>12&4);
                if ((mask & 1<<slot)==0 && VoxelId.block(data[i])!=0) {
                    mask=0;
                    break;
                }
            }
        }
        section._unsafeSetNonEmptyChildren((byte)mask);
        return new View(section,target);
    }

    void publish(Map<SectionKey,Target> plan) {
        var old=views;
        var next=new HashMap<Long,View>();
        plan.forEach((k,target)->{
            View prev=old.get(k.packed());
            next.put(k.packed(),prev!=null && prev.target.equals(target) && !dirty.contains(k) ? prev : build(k,target));
        });
        dirty.clear();
        waiting.clear();
        // When shrinking, keep old descendants readable until the replacement
        // ancestor has passed the node worker. Do not signal native air early.
        old.forEach((pos,v)->{
            if (next.containsKey(pos)) return;
            SectionKey ancestor=SectionKey.unpack(pos);
            while (ancestor.level()<4) {
                ancestor=ancestor.parent();
                if (!plan.containsKey(ancestor)) continue;
                View fallback=next.get(ancestor.packed());
                if (!fallback.ready) {
                    waiting.add(fallback);
                    next.put(pos,v);
                }
                break;
            }
        });
        // Single volatile swap, then forward events. Both readers and queued events own refs.
        views=Map.copyOf(next);
        next.forEach((key,v)->{
            if (old.get(key)!=v) {
                View prev=old.get(key);
                int flags = prev!=null && prev.section.getNonEmptyChildren()==v.section.getNonEmptyChildren() ? 1 : 3;
                nodes.worldEvent(v.section,flags,63);
            } else if (v.section.lvl<4) {
                // 63 already remeshes direct neighbours. Ancestor-only changes
                // have no same-level event, so refresh the dependent mesh once.
                var s=v.section;
                for (var d:DIRECTIONS) {
                    if (d[1]!=0) continue;
                    var k=new SectionKey(s.lvl,s.x+d[0],s.y,s.z+d[2]);
                    if (!next.containsKey(k.packed()) && !old.containsKey(k.packed())
                            && WaterFaces.changed(old,next,k)) {
                        nodes.worldEvent(s,WorldEngine.UPDATE_TYPE_BLOCK_BIT,0);
                        break;
                    }
                }
            }
        });
        old.forEach((key,v)->{
            if (!next.containsKey(key) && world.isLive()) {
                var nativeSection=world.acquire(key);
                try { nodes.worldEvent(nativeSection,3,63); }
                finally { nativeSection.release(); }
            }
            if (next.get(key)!=v) v.section.release();
        });
    }

    void close() {
        if (active==this) active=null;
        var old=views;
        views=Map.of();
        old.values().forEach(v->v.section.release());
    }

    String diag() {
        return "views="+views.size()+" local="+local.size()+" reads="+reads.sum()+" meshes="+meshes.sum()+" stale="+stale.sum();
    }
}
