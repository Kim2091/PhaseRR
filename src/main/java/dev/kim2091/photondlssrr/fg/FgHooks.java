package dev.kim2091.photondlssrr.fg;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlTexture;

import net.minecraft.client.Minecraft;

/** The mixins' entry points into frame generation: they turn Minecraft's objects into GL texture names. */
public final class FgHooks {
    private FgHooks() {
    }

    /** GlSurface.blitFromTexture. Returns true when frame generation presents the frame. */
    public static boolean onBlit(GpuTextureView view) {
        GpuTexture t = view.texture();
        if (!(t instanceof GlTexture tex)) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        boolean game = mc.level != null && mc.gui.screen() == null;
        return FgRuntime.get().submitFrame(tex.glId(), tex.getWidth(0), tex.getHeight(0), game);
    }

    /** GameRenderer.render, just before GuiRenderer.render. */
    public static void beforeGui() {
        GpuTexture t = Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (t instanceof GlTexture tex) {
            FgRuntime.get().captureHudless(tex.glId(), tex.getWidth(0), tex.getHeight(0));
        }
    }
}
