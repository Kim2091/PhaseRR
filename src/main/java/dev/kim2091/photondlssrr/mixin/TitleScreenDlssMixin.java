package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.install.DlssPrompt;

import net.minecraft.client.gui.screens.TitleScreen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The first title screen tick offers the NVIDIA download when the DLSS file is missing (DlssPrompt). */
@Mixin(value = TitleScreen.class, remap = false)
public abstract class TitleScreenDlssMixin {
    @Inject(method = "tick", at = @At("HEAD"), require = 0)
    private void phaserr$offerDownload(CallbackInfo ci) {
        DlssPrompt.onTitleTick((TitleScreen) (Object) this);
    }
}
