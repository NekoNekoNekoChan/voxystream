package dev.lodsync.server.mixin;

import dev.lodsync.server.SyncMod;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.*;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
abstract class LightMixin {
    @Shadow @Final private ServerLevel level;
    @Inject(method="onLightUpdate",at=@At("RETURN"))
    private void lodsync$light(LightLayer layer,SectionPos pos,CallbackInfo ci) {
        SyncMod.dirty(level,pos.chunk());
    }
}
