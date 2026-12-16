package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionSubmit;

import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sets the motion delta of each block model submit as a group builds it: the group reads each submit's
 * render type first, before it writes that submit's quads.
 */
@Mixin(value = BlockModelFeatureRenderer.class, remap = false)
public abstract class BlockModelFeatureRendererMixin {
    @WrapOperation(method = "buildGroup", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/feature/BlockModelFeatureRenderer$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;"),
        require = 0)
    private RenderType photonDlssRr$beginPose(BlockModelFeatureRenderer.Submit submit, Operation<RenderType> original) {
        MotionSubmit motion = (MotionSubmit) (Object) submit;
        EntityMotion.beginPose(motion.photonDlssRr$key(), motion.photonDlssRr$ordinal(), submit.pose().pose());
        return original.call(submit);
    }

    @Inject(method = "buildGroup", at = @At("RETURN"), require = 0)
    private void photonDlssRr$endPose(CallbackInfo ci) {
        EntityMotion.endSubmit();
    }
}
