package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.ModelFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Makes a model submit's motion key current while the model poses and writes its parts. */
@Mixin(value = ModelFeatureRenderer.class, remap = false)
public abstract class ModelFeatureRendererMixin {
    @Inject(method = "prepareModel", at = @At("HEAD"), require = 1)
    private void photonDlssRr$beginSubmit(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
        EntityMotion.beginSubmit(((MotionSubmit) (Object) submit).photonDlssRr$key());
    }

    @Inject(method = "prepareModel", at = @At("RETURN"), require = 1)
    private void photonDlssRr$endSubmit(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
        EntityMotion.endSubmit();
    }
}
