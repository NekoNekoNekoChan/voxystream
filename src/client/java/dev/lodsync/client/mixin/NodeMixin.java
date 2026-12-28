package dev.lodsync.client.mixin;

import dev.lodsync.client.Overlay;
import dev.lodsync.core.SectionKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.hierachical.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=NodeManager.class,remap=false)
abstract class NodeMixin {
    @Shadow @Final private Long2IntOpenHashMap activeSectionMap;
    @Shadow @Final private NodeStore nodeData;
    @Shadow private void invalidateNode(int id) { throw new AssertionError(); }
    @Shadow public abstract void processRequest(long pos);
    @Shadow public abstract void processChildChange(long pos, byte mask);

    // Only the node worker touches the dense child range. The high two bits are
    // the node kind in this ABI. Never interpret a request ID as a node index.
    @Unique private void lodsync$repair(long child) {
        if (child>>>60 >= 4 || !Overlay.enabled()) return;
        long parent = SectionKey.unpack(child).parent().packed();
        int entry = activeSectionMap.get(parent);
        if (entry>>>30 != 1) return;
        int id = entry & NodeManager.NODE_ID_MSK;
        int start = nodeData.getChildPtr(id);
        if (start<0 || start==NodeManager.SENTINEL_EMPTY_CHILD_PTR) return;
        boolean leaves = true;
        for (int i=0; i<nodeData.getChildPtrCount(id); i++) {
            if (activeSectionMap.get(nodeData.nodePosition(start+i))>>>30 != 0) {
                leaves = false;
                break;
            }
        }
        if (nodeData.getAllChildrenAreLeaf(id)!=leaves) {
            nodeData.setAllChildrenAreLeaf(id,leaves);
            invalidateNode(id);
        }
    }

    @Inject(method="updateChildSectionsInner",at=@At("RETURN"))
    private void lodsync$collapse(long key,int id,byte mask,CallbackInfo ci) { lodsync$repair(key); }

    @Inject(method="processLeafGeometryRemoval",at=@At("RETURN"))
    private void lodsync$clean(long key,CallbackInfo ci) {
        if (Overlay.enabled() && key>>>60 < 4) lodsync$repair(SectionKey.unpack(key).parent().packed());
    }

    @Redirect(method="finishRequest(ILme/cortex/voxy/client/core/rendering/hierachical/NodeChildRequest;)V",
        at=@At(value="INVOKE",target="Lme/cortex/voxy/client/core/rendering/hierachical/NodeStore;setAllChildrenAreLeaf(IZ)V"))
    private void lodsync$promote(NodeStore store,int id,boolean leaves) {
        boolean changed = store.getAllChildrenAreLeaf(id)!=leaves;
        store.setAllChildrenAreLeaf(id,leaves);
        if (changed && Overlay.enabled()) invalidateNode(id);
    }

    @Inject(method="processRequest",at=@At("HEAD"),cancellable=true)
    private void lodsync$terminal(long key,CallbackInfo ci) {
        if (key>>>60==4 || !Overlay.managed(key)) return;
        int entry=activeSectionMap.get(key);
        if (entry>>>30!=0) return;
        int id=entry & NodeManager.NODE_ID_MSK;
        if (nodeData.getNodeChildExistence(id)==0 && !nodeData.isNodeRequestInFlight(id)
                && nodeData.getNodeGeometry(id)!=NodeManager.NULL_GEOMETRY_ID) ci.cancel();
    }

    @Inject(method="removeNodeGeometry",at=@At("HEAD"),cancellable=true)
    private void lodsync$pin(long key,CallbackInfo ci) {
        if (Overlay.managed(key)) ci.cancel();
    }

    @Inject(method="processChildChange",at=@At("HEAD"),cancellable=true)
    private void lodsync$waitForParent(long key,byte mask,CallbackInfo ci) {
        if (!Overlay.managed(key)) return;
        int entry = activeSectionMap.get(key);
        if (entry>>>30 != 1) return;
        int id = entry & NodeManager.NODE_ID_MSK;
        int previous = nodeData.getNodeChildExistence(id) & 255;
        if (previous==(mask & 255)) { ci.cancel(); return; }
        if ((previous & ~mask)!=0 && !Overlay.ready(key)) {
            ci.cancel();
            if (nodeData.getNodeGeometry(id)==NodeManager.NULL_GEOMETRY_ID) processRequest(key);
        }
    }

    @Inject(method="processGeometryResult",at=@At("RETURN"))
    private void lodsync$afterMesh(BuiltSection result,CallbackInfo ci) {
        if (Overlay.acknowledge(result)) {
            int entry = activeSectionMap.get(result.position);
            if (entry>>>30==1) processChildChange(result.position,result.childExistence);
        }
    }
}
