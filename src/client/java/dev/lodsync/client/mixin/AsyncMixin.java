package dev.lodsync.client.mixin;

import dev.lodsync.client.Overlay;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.hierachical.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(value=AsyncNodeManager.class, remap=false)
abstract class AsyncMixin {
    @Redirect(method="run",at=@At(value="INVOKE",
        target="Lme/cortex/voxy/client/core/rendering/hierachical/NodeManager;processChildChange(JB)V"))
    private void lodsync$mask(NodeManager manager,long key,byte nativeMask) {
        manager.processChildChange(key,Overlay.mask((AsyncNodeManager)(Object)this,key,nativeMask));
    }

    @Redirect(method="run",at=@At(value="INVOKE",
        target="Lme/cortex/voxy/client/core/rendering/hierachical/NodeManager;processGeometryResult(Lme/cortex/voxy/client/core/rendering/building/BuiltSection;)V"))
    private void lodsync$check(NodeManager manager,BuiltSection result) {
        if (Overlay.current((AsyncNodeManager)(Object)this,result)) manager.processGeometryResult(result);
        else result.free();
    }
}
