package dev.kim2091.photondlssrr.mixin;

import static org.lwjgl.system.MemoryStack.stackPush;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import dev.kim2091.photondlssrr.fg.FgReflexIds;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkLatencySubmissionPresentIdNV;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkSubmitInfo2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Experimental (PHASERR_REFLEX_IDS=1, {@link FgReflexIds}): Minecraft's vkQueueSubmit2 of a frame Reflex marks
 * carries VkLatencySubmissionPresentIdNV with the frame's id, so the driver can count that GPU work to the
 * frame. VulkanQueue$Submission.close builds the VkSubmitInfo2s and calls KHRSynchronization2.vkQueueSubmit2KHR
 * once (read from the 26.3 jar with javap -c). Without the variable, or with no marked frame, the call is
 * passed through untouched.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.vulkan.VulkanQueue$Submission", remap = false)
public abstract class VulkanQueueSubmissionFgMixin {
    @WrapOperation(method = "close", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/KHRSynchronization2;vkQueueSubmit2KHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkSubmitInfo2$Buffer;J)I"),
        require = 0)
    private int photonDlssRr$tagSubmit(VkQueue queue, VkSubmitInfo2.Buffer submits, long fence,
                                       Operation<Integer> original) {
        long id = FgReflexIds.current();
        if (id == 0 || submits == null) {
            return original.call(queue, submits, fence);
        }
        try (MemoryStack stack = stackPush()) {
            for (int i = submits.position(); i < submits.limit(); i++) {
                VkSubmitInfo2 info = submits.get(i);
                VkLatencySubmissionPresentIdNV tag = VkLatencySubmissionPresentIdNV.calloc(stack).sType$Default()
                    .presentID(id);
                tag.pNext(info.pNext());
                info.pNext(tag.address());
            }
            return original.call(queue, submits, fence);
        }
    }
}
