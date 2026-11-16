package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

/** Image layout transitions, optionally acquiring from or releasing to the external (GL) queue family. */
public final class Barriers {
    public static final int EXTERNAL = org.lwjgl.vulkan.VK11.VK_QUEUE_FAMILY_EXTERNAL;
    public static final int IGNORED = VK_QUEUE_FAMILY_IGNORED;

    private Barriers() {
    }

    public record Transition(long image, int oldLayout, int newLayout, int srcFamily, int dstFamily) {
    }

    public static Transition of(SharedImage img, int oldLayout, int newLayout) {
        return new Transition(img.image, oldLayout, newLayout, IGNORED, IGNORED);
    }

    public static Transition acquire(SharedImage img, int oldLayout, int newLayout, int family) {
        return new Transition(img.image, oldLayout, newLayout, EXTERNAL, family);
    }

    public static Transition release(SharedImage img, int oldLayout, int newLayout, int family) {
        return new Transition(img.image, oldLayout, newLayout, family, EXTERNAL);
    }

    public static void apply(VkCommandBuffer cmd, Transition... transitions) {
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer barriers = VkImageMemoryBarrier.calloc(transitions.length, stack);
            for (int i = 0; i < transitions.length; i++) {
                Transition t = transitions[i];
                VkImageMemoryBarrier b = barriers.get(i)
                    .sType$Default()
                    .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                    .oldLayout(t.oldLayout())
                    .newLayout(t.newLayout())
                    .srcQueueFamilyIndex(t.srcFamily())
                    .dstQueueFamilyIndex(t.dstFamily())
                    .image(t.image());
                b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            }
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                null, null, barriers);
        }
    }
}
