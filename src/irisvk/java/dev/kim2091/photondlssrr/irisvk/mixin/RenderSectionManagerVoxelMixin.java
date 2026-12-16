package dev.kim2091.photondlssrr.irisvk.mixin;

import dev.kim2091.photondlssrr.irisvk.ModVoxels;

import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sodium: every section result goes through updateSectionInfo (a rebuild's output, a section that loads
 * empty, a section that unloads with null), so it is where the voxel bookkeeping learns that a section's
 * voxels changed.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerVoxelMixin {
    @Inject(method = "updateSectionInfo", at = @At("HEAD"), require = 0)
    private void photonDlssRr$sectionChanged(RenderSection render, BuiltSectionInfo info,
                                             CallbackInfoReturnable<Integer> cir) {
        ModVoxels.get().sectionInfo(this, render.getChunkX(), render.getChunkY(), render.getChunkZ(),
            info == null ? null : info.globalBlockEntities, info == null ? null : info.culledBlockEntities);
    }
}
