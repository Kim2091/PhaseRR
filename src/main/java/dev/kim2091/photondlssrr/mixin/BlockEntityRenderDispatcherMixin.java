package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.PoseStack;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Makes a block entity's motion key, from its block position, current while its renderer submits. */
@Mixin(value = BlockEntityRenderDispatcher.class, remap = false)
public abstract class BlockEntityRenderDispatcherMixin {
    @Inject(method = "submit", at = @At("HEAD"), require = 1)
    private void photonDlssRr$beginKey(BlockEntityRenderState state, PoseStack poseStack, SubmitNodeCollector collector,
                                       CameraRenderState camera, CallbackInfo ci) {
        EntityMotion.beginKey(state.blockPos == null ? 0 : EntityMotion.blockEntityKey(state.blockPos.asLong()));
    }

    @Inject(method = "submit", at = @At("RETURN"), require = 1)
    private void photonDlssRr$endKey(BlockEntityRenderState state, PoseStack poseStack, SubmitNodeCollector collector,
                                     CameraRenderState camera, CallbackInfo ci) {
        EntityMotion.endKey();
    }
}
