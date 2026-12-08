package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.motion.EntityMotion;

import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Puts the first-person arms and held items under the hand's motion key while they are submitted. Both
 * the game's {@code GameRenderer.renderItemInHand} and Iris's {@code HandRenderer} (its solid and
 * translucent hand passes) submit them here.
 */
@Mixin(value = FirstPersonHandsAndItemsRenderer.class, remap = false)
public abstract class FirstPersonHandsAndItemsRendererMixin {
    @Inject(method = "submitHandsWithItems", at = @At("HEAD"), require = 0)
    private void photonDlssRr$beginHand(CallbackInfo ci) {
        EntityMotion.beginHand();
    }

    @Inject(method = "submitHandsWithItems", at = @At("RETURN"), require = 0)
    private void photonDlssRr$endHand(CallbackInfo ci) {
        EntityMotion.endHand();
    }
}
