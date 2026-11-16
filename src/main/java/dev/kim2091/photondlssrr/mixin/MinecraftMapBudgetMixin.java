package dev.kim2091.photondlssrr.mixin;

import dev.kim2091.photondlssrr.map.MapTextureBudget;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Starts each frame's map texture budget. */
@Mixin(value = Minecraft.class, remap = false)
public abstract class MinecraftMapBudgetMixin {
    @Inject(method = "renderFrame", at = @At("HEAD"), require = 1)
    private void photonDlssRr$mapBudgetFrame(boolean advanceGameTime, CallbackInfo ci) {
        MapTextureBudget.beginFrame();
    }
}
