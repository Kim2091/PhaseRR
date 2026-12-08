package dev.kim2091.photondlssrr.irisvk.mixin;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceQueueFamilyProperties;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.fg.FgVkQueue;
import dev.kim2091.photondlssrr.vkrr.VkNgxBoot;

import it.unimi.dsi.fastutil.ints.Int2IntArrayMap;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.IntIntPair;

import java.nio.IntBuffer;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Asks Minecraft's vkCreateDevice for one more queue in its graphics family, for frame generation's present
 * thread. The static createDevice(FeatureSet, VulkanPhysicalDevice) builds its VkDeviceQueueCreateInfos from
 * VulkanPhysicalDevice.queueFamilyCreateInfoMap() (family to queue count, priorities all 0); read from the
 * 26.3 jar with javap -c. Minecraft's own queues keep their indices; the added one is the family's last. The
 * queue is added whenever the mod is enabled, so frame generation can be turned on without a restart.
 */
@Mixin(value = VulkanBackend.class, remap = false)
public abstract class VulkanBackendFgQueueMixin {
    @ModifyExpressionValue(method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
        at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;queueFamilyCreateInfoMap()Lit/unimi/dsi/fastutil/ints/Int2IntMap;"),
        require = 0)
    private static Int2IntMap photonDlssRr$addFgQueue(Int2IntMap queues,
                                                  @Local(argsOnly = true) VulkanPhysicalDevice physicalDevice) {
        try {
            RrSettings s = VkNgxBoot.settings();
            if (s == null || !s.enabled()) {
                FgVkQueue.unavailable("the mod was disabled when Minecraft created its Vulkan device; restart the game");
                return queues;
            }
            IntIntPair graphics = physicalDevice.graphicsQueueFamilyAndIndex();
            if (graphics == null) {
                FgVkQueue.unavailable("Minecraft's Vulkan device has no graphics queue family");
                return queues;
            }
            int family = graphics.leftInt();
            int used = queues.get(family);
            int available = queueCount(physicalDevice.vkPhysicalDevice(), family);
            if (used + 1 > available) {
                FgVkQueue.unavailable("Minecraft's graphics queue family " + family + " has " + available
                    + " queue(s) and Minecraft uses " + used + "; frame generation needs one more");
                RrLog.warn("Vulkan backend: no spare queue for frame generation in family " + family);
                return queues;
            }
            Int2IntMap out = new Int2IntArrayMap(queues);
            out.put(family, used + 1);
            FgVkQueue.reserved(family, used);
            RrLog.info("Vulkan backend: added queue " + used + " of family " + family + " (" + available
                + " in the family) to Minecraft's device for frame generation's present thread");
            return out;
        } catch (Throwable t) {
            FgVkQueue.unavailable("adding frame generation's queue failed: " + t);
            RrLog.error("Vulkan backend: adding frame generation's queue to Minecraft's device failed", t);
            return queues;
        }
    }

    private static int queueCount(VkPhysicalDevice pd, int family) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, count, null);
            VkQueueFamilyProperties.Buffer props = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, count, props);
            return family < props.capacity() ? props.get(family).queueCount() : 0;
        }
    }
}
