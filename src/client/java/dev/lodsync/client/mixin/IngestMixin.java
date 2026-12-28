package dev.lodsync.client.mixin;

import dev.lodsync.client.Overlay;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(value=VoxelIngestService.class, remap=false)
abstract class IngestMixin {
    @Redirect(method="processJob",at=@At(value="INVOKE",
        target="Lme/cortex/voxy/common/world/WorldUpdater;insertUpdate(Lme/cortex/voxy/common/world/WorldEngine;Lme/cortex/voxy/common/voxelization/VoxelizedSection;)V"),require=2)
    private void lodsync$local(WorldEngine world, VoxelizedSection tile) {
        WorldUpdater.insertUpdate(world,tile);
        Overlay.ingest(world,tile);
    }
}
