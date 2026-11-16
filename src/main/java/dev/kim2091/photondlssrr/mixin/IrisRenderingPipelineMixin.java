package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.iris.WindowDepth;
import dev.kim2091.photondlssrr.voxel.ModVoxels;

import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Uploads the pack's mod voxel cells at the start of Iris's shadow pass, after the begin passes and
 * before shadow_a and the shadow programs.
 *
 * Resamples the main depth over the window right after Iris's final pass. The injection point is the
 * instruction after the renderFinalPass call, which comes before the method's return, so this runs before
 * every injection at the return of finalizeLevelRendering (Physics Mod's fire and smoke) whatever the mixin
 * priorities.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class IrisRenderingPipelineMixin {
    @Inject(method = "finalizeLevelRendering", at = @At(value = "INVOKE",
        target = "Lnet/irisshaders/iris/pipeline/FinalPassRenderer;renderFinalPass()V", shift = At.Shift.AFTER),
        require = 0)
    private void photonDlssRr$afterFinalPass(CallbackInfo ci) {
        WindowDepth.afterFinalPass();
    }

    @Inject(method = "renderShadows", at = @At("HEAD"), require = 0)
    private void photonDlssRr$beforeShadows(CallbackInfo ci) {
        ModVoxels.get().beforeShadows(this);
    }
}
