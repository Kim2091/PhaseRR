package dev.kim2091.photondlssrr.irisvk.mixin;

import dev.kim2091.photondlssrr.irisvk.ModVoxels;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Iris 1.12, either backend: writes the voxel handshake at the start of beginLevelRendering, which runs
 * the pack's shadow computes (shadow.csh, shadow_a.csh) before begin.csh and the shadow pass.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class IrisRenderingPipelineVoxelMixin {
    @Inject(method = "beginLevelRendering", at = @At("HEAD"), require = 0)
    private void photonDlssRr$voxelHandshake(CallbackInfo ci) {
        ModVoxels.get().beginLevel((IrisRenderingPipeline) (Object) this);
    }
}
