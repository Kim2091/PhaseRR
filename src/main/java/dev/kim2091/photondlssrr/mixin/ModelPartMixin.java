package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.minecraft.client.model.geom.ModelPart;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sets the motion delta of each model part before its cubes write their vertices, on both the vanilla
 * and Sodium's cuboid path, which both run inside this method.
 */
@Mixin(value = ModelPart.class, remap = false)
public abstract class ModelPartMixin {
    @Inject(method = "compile", at = @At("HEAD"), require = 1)
    private void photonDlssRr$onPart(PoseStack.Pose pose, VertexConsumer consumer, int lightCoords, int overlayCoords,
                                     int color, CallbackInfo ci) {
        EntityMotion.onPart(this, pose.pose());
    }
}
