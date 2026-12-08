package dev.kim2091.photondlssrr.mixin;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;

import dev.kim2091.photondlssrr.fg.FgVkRuntime;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The Vulkan backend's window surface, for frame generation: the SDL window its VkSurfaceKHR is made on
 * (the constructor's second argument, passed to SDL_Vulkan_CreateSurface), and the size and present mode
 * each configure gives Minecraft's swapchain. On the OpenGL backend this class never loads.
 */
@Mixin(value = VulkanGpuSurface.class, remap = false)
public abstract class VulkanGpuSurfaceFgMixin {
    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void photonDlssRr$fgSurface(VulkanDevice device, long window, CallbackInfo ci) {
        FgVkRuntime.get().onSurface(window);
    }

    @Inject(method = "configure", at = @At("TAIL"), require = 0)
    private void photonDlssRr$fgConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
        FgVkRuntime.get().onConfigure(config.width(), config.height(),
            config.presentMode() == GpuSurface.PresentMode.FIFO);
    }
}
