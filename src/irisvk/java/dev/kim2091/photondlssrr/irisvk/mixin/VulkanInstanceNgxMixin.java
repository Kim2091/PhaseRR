package dev.kim2091.photondlssrr.irisvk.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.device.BackendCreationException;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.vkrr.VkNgxBoot;

import java.util.Set;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Adds the instance extensions NGX names for DLSS-RR (those the loader supports) to Minecraft's Vulkan
 * instance. The constructor counts its extension set once, just before it builds the name list for
 * vkCreateInstance (read from the 26.3 jar with javap -c); the names are added to the set right there.
 */
@Mixin(value = VulkanInstance.class, remap = false)
public abstract class VulkanInstanceNgxMixin {
    @Shadow
    private Set<String> getSupportedInstanceExtensions() throws BackendCreationException {
        throw new AssertionError();
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Ljava/util/Set;size()I", ordinal = 0),
        require = 0)
    private int photonDlssRr$addNgxInstanceExtensions(Set<String> enabled, Operation<Integer> original) {
        try {
            enabled.addAll(VkNgxBoot.instanceExtensions(getSupportedInstanceExtensions()));
        } catch (Throwable t) {
            RrLog.error("Vulkan backend: adding NGX's instance extensions failed; RR may stay off", t);
        }
        return original.call(enabled);
    }
}
