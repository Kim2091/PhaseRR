package dev.kim2091.photondlssrr.mixin;

import com.mojang.blaze3d.vertex.PoseStack;

import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.MapRenderState;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A map render state without a texture draws nothing: its map waits for its first upload. */
@Mixin(value = MapRenderer.class, remap = false)
public abstract class MapRendererBudgetMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 1)
    private void photonDlssRr$skipWithoutTexture(MapRenderState state, PoseStack poseStack,
                                                 SubmitNodeCollector collector, boolean onFrame, int lightCoords,
                                                 CallbackInfo ci) {
        if (state.texture == null) {
            ci.cancel();
        }
    }
}
