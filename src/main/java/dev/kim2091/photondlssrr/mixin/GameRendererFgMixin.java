package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.fg.FgHooks;

import net.minecraft.client.renderer.GameRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Copies the main target just before the GUI is drawn, as frame generation's HUD-less colour. */
@Mixin(value = GameRenderer.class, remap = false)
public abstract class GameRendererFgMixin {
    @Inject(method = "render", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"), require = 0)
    private void photonDlssRr$fgBeforeGui(CallbackInfo ci) {
        FgHooks.beforeGui();
    }
}
