package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.fg.FgRuntime;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Starts each frame generation frame before Minecraft renders, so the wait for a free image set comes first. */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftFgMixin {
    @Inject(method = "renderFrame", at = @At("HEAD"), require = 0)
    private void photonDlssRr$fgBeginFrame(boolean advanceGameTime, CallbackInfo ci) {
        FgRuntime.get().beginFrame();
    }
}
