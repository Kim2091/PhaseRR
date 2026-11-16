package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.voxel.ModVoxels;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the mod voxel sections dirty through the client level's own section-rebuild funnels: block
 * updates, section and range rebuilds, chunk loads and unloads.
 */
@Mixin(value = ClientLevel.class, remap = false)
public abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"), require = 0)
    private void photonDlssRr$blockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags,
                                           CallbackInfo ci) {
        ModVoxels.get().markBlock(pos.getX(), pos.getY(), pos.getZ());
    }

    @Inject(method = "setSectionDirtyWithNeighbors", at = @At("HEAD"), require = 0)
    private void photonDlssRr$sectionDirty(int x, int y, int z, CallbackInfo ci) {
        ModVoxels.get().markSections(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }

    @Inject(method = "setSectionRangeDirty", at = @At("HEAD"), require = 0)
    private void photonDlssRr$rangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, CallbackInfo ci) {
        ModVoxels.get().markSections(minX - 1, minY - 1, minZ - 1, maxX + 1, maxY + 1, maxZ + 1);
    }

    @Inject(method = "onChunkLoaded", at = @At("HEAD"), require = 0)
    private void photonDlssRr$chunkLoaded(ChunkPos pos, CallbackInfo ci) {
        ModVoxels.get().markColumns(pos.x() - 1, pos.z() - 1, pos.x() + 1, pos.z() + 1);
    }

    @Inject(method = "unload", at = @At("HEAD"), require = 0)
    private void photonDlssRr$chunkUnloaded(LevelChunk chunk, CallbackInfo ci) {
        ChunkPos pos = chunk.getPos();
        ModVoxels.get().markColumns(pos.x() - 1, pos.z() - 1, pos.x() + 1, pos.z() + 1);
    }
}
