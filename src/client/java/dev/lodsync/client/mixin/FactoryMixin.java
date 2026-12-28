package dev.lodsync.client.mixin;

import dev.lodsync.client.Overlay;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;


@Mixin(value=RenderDataFactory.class, remap=false)
abstract class FactoryMixin {
    @Redirect(method="acquireNeighborData", at=@At(value="INVOKE",
        target="Lme/cortex/voxy/common/world/WorldEngine;acquire(IIII)Lme/cortex/voxy/common/world/WorldSection;"),require=6)
    private WorldSection lodsync$face(WorldEngine world, int level, int x, int y, int z, WorldSection center, int mask) {
        return Overlay.neighbor(world,level,x,y,z,center);
    }
}
