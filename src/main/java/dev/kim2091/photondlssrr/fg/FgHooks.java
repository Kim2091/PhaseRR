package dev.kim2091.photondlssrr.fg;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;

import dev.kim2091.photondlssrr.core.Backend;
import dev.kim2091.photondlssrr.core.RrLog;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;

import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * The mixins' entry points into frame generation: they turn Minecraft's objects into GL texture names (the
 * OpenGL backend) or Vulkan images and Minecraft's command encoder (the Vulkan backend).
 */
public final class FgHooks {
    private static final SystemToast.SystemToastId NOTICE_TOAST = new SystemToast.SystemToastId(10000L);

    /** Minecraft's Vulkan command encoder as {@link FgVkRuntime} uses it, the way its own swapchain blit does. */
    private static final FgVkRuntime.Encoder VK_ENCODER = new FgVkRuntime.Encoder() {
        @Override
        public VkCommandBuffer begin() {
            return encoder().allocateAndBeginTransientCommandBuffer();
        }

        @Override
        public void execute(VkCommandBuffer cmd) {
            int r = VK10.vkEndCommandBuffer(cmd);
            if (r != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer (frame generation) failed: VkResult " + r);
            }
            encoder().execute(cmd);
        }

        @Override
        public void waitSemaphore(long semaphore, long stageMask2) {
            encoder().waitSemaphore(semaphore, 0L, stageMask2);
        }

        @Override
        public void signalSemaphore(long semaphore, long stageMask2) {
            encoder().signalSemaphore(semaphore, 0L, stageMask2);
        }
    };

    private FgHooks() {
    }

    private static VulkanCommandEncoder encoder() {
        return (VulkanCommandEncoder) ((FrontendCommandEncoder) RenderSystem.getDevice().createCommandEncoder())
            .backend();
    }

    /** Shows a frame generation notice ({@link FgNotice}) as a toast and a chat line. Called once at start-up. */
    public static void installNoticeSink() {
        FgNotice.setSink(reason -> {
            RrLog.warn("Frame generation is on but not running: " + reason);
            try {
                Minecraft mc = Minecraft.getInstance();
                SystemToast.addOrUpdate(mc.gui.toastManager(), NOTICE_TOAST,
                    Component.translatable("phaserr.fg.notice.title"), Component.translatable("phaserr.fg.notice.toast"));
                mc.gui.chatListener().handleSystemMessage(Component.translatable("phaserr.fg.notice.chat", reason), false);
            } catch (Throwable t) {
                RrLog.warn("Frame generation notice could not be shown: " + t);
            }
        });
    }

    private static boolean gameFrame() {
        Minecraft mc = Minecraft.getInstance();
        return mc.level != null && mc.gui.screen() == null;
    }

    /**
     * Minecraft.run, just before it polls input (RenderSystem.pollEvents) for the next tick and frame: the
     * low latency wait (Reflex or the frame cap) and the start of the frame's Reflex markers.
     */
    public static void frameStart() {
        if (Backend.isVulkan()) {
            FgVkRuntime.get().frameStart(VK_ENCODER);
        } else {
            FgRuntime.get().frameStart();
        }
    }

    /** Minecraft.renderFrame, just before GameRenderer.render records the frame. */
    public static void beforeRender() {
        if (Backend.isVulkan()) {
            FgVkRuntime.get().beforeRender();
        }
    }

    /** The F3 line: frame generation's rate and latency. */
    public static String debugLine() {
        return Backend.isVulkan() ? FgVkRuntime.get().debugLine() : FgRuntime.get().debugLine();
    }

    /** Minecraft.renderFrame, at its start. */
    public static void beginFrame() {
        boolean inGame = gameFrame();
        FgNotice.frame(inGame);
        dev.kim2091.photondlssrr.install.DlssPrompt.frame(inGame);
        if (Backend.isVulkan()) {
            FgVkRuntime.get().beginFrame(VK_ENCODER);
        } else {
            FgRuntime.get().beginFrame();
        }
    }

    /** GlSurface.blitFromTexture. Returns true when frame generation presents the frame. */
    public static boolean onBlit(GpuTextureView view) {
        GpuTexture t = view.texture();
        if (!(t instanceof GlTexture tex)) {
            return false;
        }
        return FgRuntime.get().submitFrame(tex.glId(), tex.getWidth(0), tex.getHeight(0), gameFrame());
    }

    /** GameRenderer.render, just before GuiRenderer.render. */
    public static void beforeGui() {
        GpuTexture t = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (t instanceof GlTexture tex) {
            FgRuntime.get().captureHudless(tex.glId(), tex.getWidth(0), tex.getHeight(0));
        } else if (t instanceof VulkanGpuTexture tex) {
            FgVkRuntime.get().captureHudless(VK_ENCODER, tex.vkImage(), tex.getWidth(0), tex.getHeight(0));
        }
    }

    /** Minecraft.renderFrame's GpuSurface.acquireNextTexture: true when it must be skipped (Vulkan backend). */
    public static boolean skipAcquire() {
        return Backend.isVulkan() && FgVkRuntime.get().skipAcquire();
    }

    /** Minecraft.renderFrame, just before CommandEncoder.submit (Vulkan backend). */
    public static void beforeSubmit() {
        if (!Backend.isVulkan()) {
            return;
        }
        GpuTexture t = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (t instanceof VulkanGpuTexture tex) {
            FgVkRuntime.get().endFrame(VK_ENCODER, tex.vkImage(), tex.getWidth(0), tex.getHeight(0), gameFrame());
        }
    }

    /** Minecraft.renderFrame, right after CommandEncoder.submit (Vulkan backend). */
    public static void afterSubmit() {
        if (Backend.isVulkan()) {
            FgVkRuntime.get().afterSubmit();
        }
    }
}
