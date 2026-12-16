package dev.kim2091.photondlssrr.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;

import dev.kim2091.photondlssrr.fg.FgVkRuntime;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stops frame generation before Minecraft destroys its Vulkan device (at exit): the shim's present thread
 * uses a queue of that device and a swapchain made on it.
 */
@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceFgMixin {
    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void photonDlssRr$fgDeviceClose(CallbackInfo ci) {
        FgVkRuntime.get().shutdown();
    }
}
