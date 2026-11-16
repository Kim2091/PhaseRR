package dev.kim2091.photondlssrr.irisvk.mixin;

import dev.kim2091.photondlssrr.iris.WindowDepth;

import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Iris 1.12 on the OpenGL backend: resamples the main depth over the window right after Iris's final
 * pass. The injection point is the instruction after the renderFinalPass call, which comes before the
 * method's return, so this runs before every injection at the return of finalizeLevelRendering whatever
 * the mixin priorities. On the Vulkan backend it does nothing.
 */
@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class IrisRenderingPipelineGlMixin {
    @Inject(method = "finalizeLevelRendering", at = @At(value = "INVOKE",
        target = "Lnet/irisshaders/iris/pipeline/FinalPassRenderer;renderFinalPass()V", shift = At.Shift.AFTER),
        require = 0)
    private void photonDlssRr$afterFinalPassGl(CallbackInfo ci) {
        if (GraphicsBackend.isOpenGL()) {
            WindowDepth.afterFinalPass();
        }
    }
}
