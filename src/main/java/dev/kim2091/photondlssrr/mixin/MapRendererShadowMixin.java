package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.PoseStack;

import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.MapRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A map render state without a texture is one the shadow pass left unextracted; it draws nothing. Iris
 * already cancels map draws in that pass, so this only guards against a missing texture.
 */
@Mixin(value = MapRenderer.class, remap = false)
public abstract class MapRendererShadowMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 1)
    private void photonDlssRr$skipUnextracted(MapRenderState state, PoseStack poseStack, SubmitNodeCollector collector,
                                              boolean onFrame, int lightCoords, CallbackInfo ci) {
        if (state.texture == null) {
            ci.cancel();
        }
    }
}
