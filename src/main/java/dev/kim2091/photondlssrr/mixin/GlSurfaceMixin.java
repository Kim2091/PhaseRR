package dev.kim2091.photondlssrr.mixin;

import com.mojang.renderpearl.backend.opengl.GlSurface;

import dev.kim2091.photondlssrr.iris.HookWatch;
import dev.kim2091.photondlssrr.iris.IrisPresence;
import dev.kim2091.photondlssrr.iris.WindowDepth;
import dev.kim2091.photondlssrr.motion.EntityMotion;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Runs the mod's per-frame work just before the OpenGL backend swaps buffers. */
@Mixin(value = GlSurface.class, remap = false)
public abstract class GlSurfaceMixin {
    @Shadow
    private int swapchainWidth;

    @Shadow
    private int swapchainHeight;

    @Inject(method = "present", at = @At("HEAD"), require = 0)
    private void photonDlssRr$beforePresent(CallbackInfo ci) {
        RrRuntime.get().onPresent(swapchainWidth, swapchainHeight);
        EntityMotion.onPresent();
        if (IrisPresence.LOADED) {
            HookWatch.afterPresent();
            WindowDepth.afterPresent();
        }
    }
}
