package dev.lodsync.server.mixin;

import dev.lodsync.server.SyncMod;
import net.minecraft.server.level.*;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;

@Mixin(ChunkMap.class)
abstract class BiomeMixin {
    @Shadow @Final private ServerLevel level;
    @Inject(method="resendBiomesForChunks",at=@At("HEAD"))
    private void lodsync$biomes(List<ChunkAccess> chunks,CallbackInfo ci) {
        for (var chunk:chunks) SyncMod.dirty(level,chunk.getPos());
    }
}
