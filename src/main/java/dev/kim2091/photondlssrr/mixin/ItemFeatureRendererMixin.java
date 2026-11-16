package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.ItemFeatureRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Sets the motion delta of an item submit while its quads, glint included, are written. */
@Mixin(value = ItemFeatureRenderer.class, remap = false)
public abstract class ItemFeatureRendererMixin {
    @Inject(method = "prepareSubmit", at = @At("HEAD"), require = 1)
    private void photonDlssRr$beginPose(ItemFeatureRenderer.Submit submit, CallbackInfo ci) {
        MotionSubmit motion = (MotionSubmit) (Object) submit;
        EntityMotion.beginPose(motion.photonDlssRr$key(), motion.photonDlssRr$ordinal(), submit.pose().pose());
    }

    @Inject(method = "prepareSubmit", at = @At("RETURN"), require = 1)
    private void photonDlssRr$endPose(ItemFeatureRenderer.Submit submit, CallbackInfo ci) {
        EntityMotion.endSubmit();
    }
}
