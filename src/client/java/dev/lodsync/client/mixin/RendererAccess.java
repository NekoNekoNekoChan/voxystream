package dev.lodsync.client.mixin;

import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value=VoxyRenderSystem.class, remap=false)
public interface RendererAccess {
    @Accessor("nodeManager") AsyncNodeManager lodsync$nodes();
}
