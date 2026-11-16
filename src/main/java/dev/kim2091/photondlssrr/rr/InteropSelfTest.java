package dev.kim2091.photondlssrr.rr;

import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.opengl.GL11.glFlush;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.vk.Barriers;
import dev.kim2091.photondlssrr.vk.SharedImage;
import dev.kim2091.photondlssrr.vk.SharedSemaphore;
import dev.kim2091.photondlssrr.vk.VkContext;

import java.util.List;
import java.util.Locale;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageSubresourceRange;

/**
 * GL clears image A, Vulkan clears image B and copies the left half of A into it, GL reads B back.
 * Both directions of the semaphore handoff and both memory imports are exercised.
 */
public final class InteropSelfTest {
    public static final int SIZE = 256;
    static final float[] GL_COLOR = {1.0f, 0.25f, 0.0f, 1.0f};
    static final float[] VK_COLOR = {0.0f, 0.5f, 1.0f, 1.0f};

    public record Result(boolean pass, String summary, List<SharedImage> images) {
    }

    private InteropSelfTest() {
    }

    public static Result run(VkContext vk, SharedSemaphore glDone, SharedSemaphore vkDone) {
        SharedImage a = new SharedImage(vk, "selftest-a", SharedImage.Format.RGBA16F, SIZE, SIZE);
        SharedImage b;
        try {
            b = new SharedImage(vk, "selftest-b", SharedImage.Format.RGBA16F, SIZE, SIZE);
        } catch (RuntimeException e) {
            a.close();
            throw e;
        }
        try {
            int preErrors;
            int glErrorAfterSignal;
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                preErrors = GlInterop.drainErrors();
                GlInterop.clear(a.glFramebuffer, GL_COLOR[0], GL_COLOR[1], GL_COLOR[2], GL_COLOR[3]);
                glSignalSemaphoreEXT(glDone.gl, new int[0], new int[] {a.glTexture},
                    new int[] {GL_LAYOUT_TRANSFER_SRC_EXT});
                glFlush();
                glErrorAfterSignal = GlInterop.drainErrors();
            }

            int family = vk.queueFamily();
            VkCommandBuffer cmd = vk.begin();
            Barriers.apply(cmd,
                Barriers.acquire(a, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, family),
                Barriers.of(b, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL));
            try (MemoryStack stack = stackPush()) {
                VkClearColorValue clear = VkClearColorValue.calloc(stack);
                clear.float32(0, VK_COLOR[0]).float32(1, VK_COLOR[1]).float32(2, VK_COLOR[2]).float32(3, VK_COLOR[3]);
                VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                vkCmdClearColorImage(cmd, b.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
                Barriers.apply(cmd, Barriers.of(b, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL));
                VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
                region.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                region.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                region.get(0).extent().set(SIZE / 2, SIZE, 1);
                vkCmdCopyImage(cmd, a.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, b.image,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
            }
            Barriers.apply(cmd,
                Barriers.release(a, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, family),
                Barriers.release(b, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family));
            vk.submitAndWait(glDone.vk, vkDone.vk);

            float[] left;
            float[] right;
            int glErrorAfter;
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                glWaitSemaphoreEXT(vkDone.gl, new int[0], new int[] {a.glTexture, b.glTexture},
                    new int[] {GL_LAYOUT_TRANSFER_SRC_EXT, GL_LAYOUT_SHADER_READ_ONLY_EXT});
                left = GlInterop.readPixel(b.glFramebuffer, SIZE / 4, SIZE / 2);
                right = GlInterop.readPixel(b.glFramebuffer, 3 * SIZE / 4, SIZE / 2);
                glErrorAfter = GlInterop.drainErrors();
            }

            boolean leftOk = close(left, GL_COLOR);
            boolean rightOk = close(right, VK_COLOR);
            boolean glOk = glErrorAfterSignal == GL_NO_ERROR && glErrorAfter == GL_NO_ERROR;
            boolean vkOk = vk.validationErrors() == 0;
            boolean pass = leftOk && rightOk && glOk && vkOk;
            String summary = String.format(Locale.ROOT,
                "%s: left (GL clear, copied by Vulkan) = %s expected %s; right (Vulkan clear) = %s expected %s; "
                    + "GL errors %s/%s; Vulkan validation errors %d%s",
                pass ? "PASS" : "FAIL", fmt(left), fmt(GL_COLOR), fmt(right), fmt(VK_COLOR),
                GlInterop.errorName(glErrorAfterSignal), GlInterop.errorName(glErrorAfter), vk.validationErrors(),
                vk.validationEnabled() ? "" : " (validation off)");
            if (preErrors != GL_NO_ERROR) {
                summary += "; a GL error was already pending before the test: " + GlInterop.errorName(preErrors);
            }
            return new Result(pass, summary, List.of(b, a));
        } catch (RuntimeException e) {
            vk.waitIdle();
            a.close();
            b.close();
            throw e;
        }
    }

    private static boolean close(float[] got, float[] want) {
        for (int i = 0; i < 4; i++) {
            if (Math.abs(got[i] - want[i]) > 0.01f) {
                return false;
            }
        }
        return true;
    }

    static String fmt(float[] c) {
        return String.format(Locale.ROOT, "(%.3f, %.3f, %.3f, %.3f)", c[0], c[1], c[2], c[3]);
    }
}
