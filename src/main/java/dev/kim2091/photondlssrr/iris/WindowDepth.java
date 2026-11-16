package dev.kim2091.photondlssrr.iris;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlTexture;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.gl.DepthUpscale;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.util.Locale;

import net.minecraft.client.Minecraft;

/**
 * Gives window-mapped readers of the main depth texture a depth that matches the upscaled image. The Iris
 * hook arms one resample per frame once it has found the pack's RR guides and their render size; right
 * after Iris's final pass, and so before anything injected at the return of finalizeLevelRendering (Physics
 * Mod's fire and smoke), the render rectangle of the main depth is resampled over the whole window.
 *
 * Nothing later in the frame reads the rectangle layout: Minecraft clears the main depth before the vanilla
 * hand pass and again before the GUI, and the next level pass starts from a clear.
 */
public final class WindowDepth {
    static final String STATUS = "Full-window depth";

    private static boolean armed;
    private static int renderWidth;
    private static int renderHeight;
    private static int windowWidth;
    private static int windowHeight;
    private static int frameCounter;

    private static DepthUpscale upscale;
    private static String failure;
    private static boolean warnedHook;
    private static long lastStatusNanos;
    private static long lastLogNanos;

    private WindowDepth() {
    }

    /** Called by the Iris hook with the frame's render and window (colortex0) sizes. */
    public static void arm(int renderW, int renderH, int windowW, int windowH, int counter) {
        armed = true;
        renderWidth = renderW;
        renderHeight = renderH;
        windowWidth = windowW;
        windowHeight = windowH;
        frameCounter = counter;
    }

    /** Lets a resample that failed run again; called when the config is saved. */
    public static void retry() {
        failure = null;
    }

    /** Called right after Iris's final pass, inside finalizeLevelRendering. */
    public static void afterFinalPass() {
        if (!armed) {
            return;
        }
        armed = false;
        warnedHook = false;
        RrSettings s = RrRuntime.get().settings();
        if (s == null || !s.enabled() || !s.fullWindowDepth()) {
            release();
            RrStatus.setIfChanged(STATUS, "off (config)");
            return;
        }
        if (renderWidth == windowWidth && renderHeight == windowHeight) {
            RrStatus.setIfChanged(STATUS, "not needed: the pack renders at the window size");
            return;
        }
        if (failure != null) {
            return;
        }
        try {
            GpuTexture depth = Minecraft.getInstance().gameRenderer.mainRenderTarget().getDepthTexture();
            if (!(depth instanceof GlTexture gl)) {
                fail("the main depth texture is not an OpenGL texture (" + depth + ")");
                return;
            }
            if (depth.getWidth(0) != windowWidth || depth.getHeight(0) != windowHeight) {
                RrStatus.setIfChanged(STATUS, String.format(Locale.ROOT,
                    "skipped: the main depth is %dx%d but colortex0 is %dx%d", depth.getWidth(0), depth.getHeight(0),
                    windowWidth, windowHeight));
                return;
            }
            if (upscale == null) {
                upscale = new DepthUpscale();
            }
            float jx = 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_X, frameCounter);
            float jy = 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_Y, frameCounter);
            upscale.run(new DepthUpscale.Frame(gl.glId(), renderWidth, renderHeight, jx, jy));
            report();
        } catch (Throwable t) {
            RrLog.error("Full-window depth failed; Physics Mod's fire and smoke keep the render-rectangle depth", t);
            fail(String.valueOf(t));
        }
    }

    /** Called once per presented frame; reports an armed resample the final-pass hook never ran. */
    public static void afterPresent() {
        if (armed) {
            armed = false;
            if (!warnedHook) {
                warnedHook = true;
                RrStatus.set(STATUS, "WARNING: the hook after Iris's final pass did not run (see the mixin lines in "
                    + "latest.log); the main depth keeps the render-rectangle layout");
            }
        }
    }

    private static void report() {
        long now = System.nanoTime();
        if (now - lastStatusNanos < 1_000_000_000L) {
            return;
        }
        lastStatusNanos = now;
        String text = String.format(Locale.ROOT, "on, render %dx%d -> window %dx%d, scratch %.1f MB, GPU %s",
            renderWidth, renderHeight, windowWidth, windowHeight, upscale.scratchBytes() / 1048576.0,
            upscale.timing.describe());
        RrStatus.setQuiet(STATUS, text);
        if (now - lastLogNanos >= 10_000_000_000L) {
            lastLogNanos = now;
            RrLog.info(STATUS + ": " + text);
        }
    }

    private static void fail(String why) {
        failure = why;
        release();
        RrStatus.set(STATUS, "FAIL (press Save in the config screen to retry): " + why);
    }

    private static void release() {
        if (upscale != null) {
            try {
                upscale.close();
            } catch (Throwable t) {
                RrLog.warn("Closing the depth resample failed: " + t);
            }
            upscale = null;
        }
    }
}
