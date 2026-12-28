package dev.lodsync.client.mixin;

import dev.lodsync.client.ClientSession;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=VoxyRenderSystem.class, remap=false)
abstract class RendererMixin {
    @Inject(method="shutdown",at=@At("HEAD"))
    private void lodsync$close(CallbackInfo ci) { ClientSession.shutdown((VoxyRenderSystem)(Object)this); }
}
