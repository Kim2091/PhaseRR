package dev.kim2091.photondlssrr.irisvk.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Tells whether Minecraft's encoder has a render pass open, where copies and NGX's dispatches are not allowed. */
@Mixin(value = VulkanCommandEncoder.class, remap = false)
public interface VulkanCommandEncoderVkAccessor {
    @Accessor("currentRenderPass")
    VulkanRenderPass photonDlssRr$getCurrentRenderPass();
}
