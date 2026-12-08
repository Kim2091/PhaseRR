package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;

import com.mojang.renderpearl.api.textures.GpuTextureView;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks the first-person hand pass: its arms and held items are submitted and drawn inside
 * {@code renderItemInHand}, under the hand's motion key, with the camera's view rotation.
 */
@Mixin(value = GameRenderer.class, remap = false)
public abstract class GameRendererHandMixin {
    @Inject(method = "renderItemInHand", at = @At("HEAD"), require = 0)
    private void photonDlssRr$beginHand(CameraRenderState camera, PlayerRenderState player, GpuTextureView target,
                                        CallbackInfo ci) {
        EntityMotion.beginHand(camera == null ? null : camera.viewRotationMatrix);
    }

    @Inject(method = "renderItemInHand", at = @At("RETURN"), require = 0)
    private void photonDlssRr$endHand(CameraRenderState camera, PlayerRenderState player, GpuTextureView target,
                                      CallbackInfo ci) {
        EntityMotion.endHand();
    }
}
