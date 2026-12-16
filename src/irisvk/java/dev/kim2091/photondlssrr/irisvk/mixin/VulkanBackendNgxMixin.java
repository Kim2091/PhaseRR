package dev.kim2091.photondlssrr.irisvk.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanUtils;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.fg.FgReflexIds;
import dev.kim2091.photondlssrr.vkrr.VkNgxBoot;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDevicePresentIdFeaturesKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Adds the device extensions NGX names for DLSS-RR (those the GPU supports) to the feature set Minecraft
 * creates its Vulkan device with, plus the Vulkan 1.2 features NGX uses when the GPU has them, so NGX can
 * run on Minecraft's own device. Nothing is added while the mod is disabled or the shim is missing.
 */
@Mixin(value = VulkanBackend.class, remap = false)
public abstract class VulkanBackendNgxMixin {
    @ModifyExpressionValue(method = "createDevice(Lcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
        at = @At(value = "NEW", target = "(Ljava/lang/String;Ljava/util/Collection;)Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;"),
        require = 0)
    private FeatureSet photonDlssRr$addNgxDeviceExtensions(FeatureSet enabled, @Local VulkanInstance instance,
                                                           @Local VulkanPhysicalDevice physicalDevice) {
        try {
            VkPhysicalDevice pd = physicalDevice.vkPhysicalDevice();
            List<String> extensions = VkNgxBoot.deviceExtensions(instance.vkInstance().address(), pd.address(),
                VulkanUtils.enumerateExtensions(pd));
            if (extensions.isEmpty()) {
                return enabled;
            }
            Set<VulkanFeature> features = Set.of();
            VkNgxBoot.presentIdFeature(false);
            try {
                Set<VulkanFeature> asked = new LinkedHashSet<>(List.of(
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "descriptorIndexing")));
                VulkanFeature presentId = null;
                if (FgReflexIds.ENABLED && extensions.contains("VK_KHR_present_id")) {
                    // Experimental Reflex frame ids: VkPresentIdKHR on the real frame's present needs it.
                    presentId = new VulkanFeature(new VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR.class),
                        "presentId");
                    asked.add(presentId);
                }
                FeatureSet wanted = new FeatureSet("PhaseRR NGX features", Set.of(), asked);
                features = wanted.supportedFeatures(pd);
                VkNgxBoot.presentIdFeature(presentId != null && features.contains(presentId));
            } catch (Throwable t) {
                RrLog.warn("Vulkan backend: could not ask for NGX's Vulkan 1.2 features (" + t + "); adding the "
                    + "extensions only");
            }
            FeatureSet ngx = new FeatureSet("PhaseRR NGX (DLSS-RR)", new LinkedHashSet<>(extensions), features);
            RrLog.info("Vulkan backend: NGX feature set for Minecraft's device: " + extensions.size()
                + " extension(s), features " + features);
            return enabled.composite(ngx);
        } catch (Throwable t) {
            RrLog.error("Vulkan backend: adding NGX's extensions to Minecraft's device failed; RR stays off", t);
            return enabled;
        }
    }
}
