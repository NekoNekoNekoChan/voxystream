package dev.lodsync.client.mixin;

import dev.lodsync.client.Overlay;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value=RenderGenerationService.class, remap=false)
abstract class GenerationMixin {
    @Shadow @Final private WorldEngine world;
    @Inject(method="acquireSection",at=@At("HEAD"),cancellable=true)
    private void lodsync$acquire(long pos, CallbackInfoReturnable<WorldSection> cir) {
        WorldSection view = Overlay.acquire(world,pos);
        if (view!=null) cir.setReturnValue(view);
    }

    @Redirect(method="processJob",at=@At(value="INVOKE",
        target="Lme/cortex/voxy/client/core/rendering/building/RenderDataFactory;generateMesh(Lme/cortex/voxy/common/world/WorldSection;)Lme/cortex/voxy/client/core/rendering/building/BuiltSection;"))
    private BuiltSection lodsync$generate(RenderDataFactory factory, WorldSection held) {
        return Overlay.generate(world,factory,held);
    }
}
