package dev.kim2091.photondlssrr.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.opengl.GlSurface;

import dev.kim2091.photondlssrr.fg.FgHooks;
import dev.kim2091.photondlssrr.fg.FgRuntime;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lets frame generation present: it learns the window and its size from configure, takes the finished
 * frame instead of the blit to the window, and skips SDL_GL_SwapWindow for the frames it presented.
 */
@Mixin(value = GlSurface.class, remap = false)
public abstract class GlSurfaceFgMixin {
    @Shadow
    @Final
    private long windowHandle;

    @Inject(method = "configure", at = @At("TAIL"), require = 0)
    private void photonDlssRr$fgConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
        FgRuntime.get().onConfigure(windowHandle, config.width(), config.height(),
            config.presentMode() == GpuSurface.PresentMode.FIFO);
    }

    @Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true, require = 0)
    private void photonDlssRr$fgBlit(CommandEncoderBackend encoder, GpuTextureView view, CallbackInfo ci) {
        if (FgHooks.onBlit(view)) {
            ci.cancel();
        }
    }

    @WrapOperation(method = "present", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/sdl/SDLVideo;SDL_GL_SwapWindow(J)Z"), require = 0)
    private boolean photonDlssRr$fgSwap(long window, Operation<Boolean> original) {
        if (FgRuntime.get().skipSwap()) {
            return true;
        }
        return original.call(window);
    }
}
