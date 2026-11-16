package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.motion.MotionKeyHolder;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.Entity;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Tags each extracted entity render state with its entity's motion key and makes that key current while
 * the entity's renderer submits.
 */
@Mixin(value = EntityRenderDispatcher.class, remap = false)
public abstract class EntityRenderDispatcherMixin {
    @Inject(method = "extractEntity", at = @At("RETURN"), require = 1)
    private void photonDlssRr$tagState(Entity entity, float partialTick, CallbackInfoReturnable<EntityRenderState> cir) {
        if (cir.getReturnValue() instanceof MotionKeyHolder holder) {
            holder.photonDlssRr$setKey(EntityMotion.entityKey(entity.getId()));
        }
    }

    @Inject(method = "submit", at = @At("HEAD"), require = 1)
    private void photonDlssRr$beginKey(EntityRenderState state, CameraRenderState camera, double x, double y, double z,
                                       PoseStack poseStack, SubmitNodeCollector collector, CallbackInfo ci) {
        EntityMotion.beginKey(((MotionKeyHolder) state).photonDlssRr$key());
    }

    @Inject(method = "submit", at = @At("RETURN"), require = 1)
    private void photonDlssRr$endKey(EntityRenderState state, CameraRenderState camera, double x, double y, double z,
                                     PoseStack poseStack, SubmitNodeCollector collector, CallbackInfo ci) {
        EntityMotion.endKey();
    }
}
