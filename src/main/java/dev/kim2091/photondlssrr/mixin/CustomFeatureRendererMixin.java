package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sets the motion delta of each custom geometry submit (experience orbs, the fishing line, paintings,
 * guardian beams, the dragon) as a group builds it: the group reads each submit's render type first.
 */
@Mixin(value = CustomFeatureRenderer.class, remap = false)
public abstract class CustomFeatureRendererMixin {
    @WrapOperation(method = "buildGroup", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/CustomFeatureRenderer$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;"),
        require = 0)
    private RenderType photonDlssRr$beginPose(CustomFeatureRenderer.Submit submit, Operation<RenderType> original) {
        MotionSubmit motion = (MotionSubmit) (Object) submit;
        EntityMotion.beginPose(motion.photonDlssRr$key(), motion.photonDlssRr$ordinal(), submit.pose().pose());
        return original.call(submit);
    }

    @Inject(method = "buildGroup", at = @At("RETURN"), require = 0)
    private void photonDlssRr$endPose(CallbackInfo ci) {
        EntityMotion.endSubmit();
    }
}
