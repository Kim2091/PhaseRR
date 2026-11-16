package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Starts each entity motion frame before the main level pass submits its entities and block entities. */
@Mixin(value = LevelRenderer.class, remap = false)
public abstract class LevelRendererMixin {
    @Inject(method = "submitFeatures", at = @At("HEAD"), require = 1)
    private void photonDlssRr$beginFrame(LevelRenderState state, SubmitNodeCollector collector, boolean blockOutline,
                                         CallbackInfo ci) {
        EntityMotion.beginFrame(state.cameraRenderState.pos);
    }
}
