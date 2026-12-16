package dev.kim2091.photondlssrr.harness;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL44C.glBufferStorage;
import static org.lwjgl.sdl.SDLVideo.SDL_GL_SwapWindow;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgMode;
import dev.kim2091.photondlssrr.fg.FgRuntime;
import dev.kim2091.photondlssrr.fg.FgSettings;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.rr.FrameRequest;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.lwjgl.system.MemoryUtil;

/**
 * Drives frame generation the way the mixins do, on the harness window: each frame runs RR on a scene
 * with a square moving to the right (motion of -speed render pixels in the guide buffer, the pack's
 * current-to-previous convention), takes the RR output as the HUD-less colour, draws a white "HUD" bar
 * into a copy of it as the final colour, and submits that. Passes when the present thread runs every frame
 * without an error and, for generating modes, generated frames were presented.
 */
final class FrameGenTest {
    private static final Pattern MAX = Pattern.compile("MultiFrameCountMax=(\\d+)");

    record Result(boolean pass, String summary) {
    }

    private FrameGenTest() {
    }

    static Result run(RrRuntime rt, long window, FgMode mode, int outW, int outH, float scale, int frames) {
        String label = "Frame generation test " + mode;
        int renderW = (int) (long) ((float) outW * scale);
        int renderH = (int) (long) ((float) outH * scale);
        int pixels = renderW * renderH;
        int colorTex = 0;
        int finalTex = 0;
        int finalFbo = 0;
        int sceneFbo = 0;
        int[] buffers = new int[4];
        FgRuntime fg = FgRuntime.get();
        try {
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                colorTex = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, colorTex);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, outW, outH, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
                finalTex = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, finalTex);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, outW, outH, 0, GL_RGBA, GL_UNSIGNED_BYTE, (ByteBuffer) null);
                finalFbo = glGenFramebuffers();
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, finalFbo);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, finalTex, 0);
                sceneFbo = glGenFramebuffers();
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, sceneFbo);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTex, 0);

                ByteBuffer normals = MemoryUtil.memAlloc(pixels * 8).order(ByteOrder.nativeOrder());
                ByteBuffer albedo = MemoryUtil.memAlloc(pixels * 8).order(ByteOrder.nativeOrder());
                ByteBuffer motionDepth = MemoryUtil.memCalloc(pixels * 4 * 2).order(ByteOrder.nativeOrder());
                short one = Float.floatToFloat16(1.0f);
                short zero = Float.floatToFloat16(0.0f);
                short speed = Float.floatToFloat16(-4.0f);
                for (int i = 0; i < pixels; i++) {
                    normals.putShort(i * 8, zero).putShort(i * 8 + 2, one).putShort(i * 8 + 4, zero)
                        .putShort(i * 8 + 6, one);
                    albedo.putInt(i * 4, 0xff808080);
                    albedo.putInt(pixels * 4 + i * 4, 0xff0a0a0a);
                    motionDepth.putShort(i * 4, speed).putShort(i * 4 + 2, zero);
                    motionDepth.putFloat(pixels * 4 + i * 4, 10.0f);
                }
                buffers[0] = immutable(normals);
                buffers[1] = immutable(albedo);
                buffers[2] = immutable(motionDepth);
                buffers[3] = immutable(MemoryUtil.memCalloc(RrFrame.HANDSHAKE_BYTES));
                MemoryUtil.memFree(normals);
                MemoryUtil.memFree(albedo);
                MemoryUtil.memFree(motionDepth);
            }

            // -Dphotondlssrr.harness.fgWindow=0/1/2: auto, child window (Wayland: subsurface), game window.
            fg.configure(new FgSettings(mode, Integer.getInteger("photondlssrr.harness.fgWindow", 0), true, false, false,
                false, true));
            fg.onConfigure(window, outW, outH, false);
            int presentedByMod = 0;
            int glError = GL_NO_ERROR;
            long t0 = System.nanoTime();
            long due = t0;
            for (int f = 0; f < frames; f++) {
                fg.beginFrame();
                try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, sceneFbo);
                    glClearColor(0.2f, 0.2f, 0.25f, 1.0f);
                    glClear(GL_COLOR_BUFFER_BIT);
                    glEnable(GL_SCISSOR_TEST);
                    int x = (f * 4) % Math.max(1, renderW - renderH / 4);
                    glScissor(x, renderH / 3, renderH / 4, renderH / 4);
                    glClearColor(0.9f, 0.6f, 0.2f, 1.0f);
                    glClear(GL_COLOR_BUFFER_BIT);
                    glDisable(GL_SCISSOR_TEST);
                }
                rt.runFrame(new FrameRequest(colorTex, outW, outH, renderW, renderH, scale, buffers[0], buffers[1],
                    buffers[2], buffers[3], f, f == 0, false, RealFrameTest.camera(f, (float) renderW / renderH)));
                fg.captureHudless(colorTex, outW, outH);
                try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                    GlInterop.blit(sceneFbo, outW, outH, finalFbo, 0, 0, outW, outH, false);
                    glBindFramebuffer(GL_DRAW_FRAMEBUFFER, finalFbo);
                    glEnable(GL_SCISSOR_TEST);
                    glScissor(outW / 4, 8, outW / 2, outH / 20);
                    glClearColor(1.0f, 1.0f, 1.0f, 1.0f);
                    glClear(GL_COLOR_BUFFER_BIT);
                    glDisable(GL_SCISSOR_TEST);
                }
                if (fg.submitFrame(finalTex, outW, outH, true)) {
                    presentedByMod++;
                }
                if (!fg.skipSwap()) {
                    SDL_GL_SwapWindow(window);
                }
                int e = GlInterop.drainErrors();
                if (e != GL_NO_ERROR && glError == GL_NO_ERROR) {
                    glError = e;
                }
                // About 35 fps, as ptpack runs; a late frame moves the schedule instead of bunching the next ones.
                due = Math.max(due + (long) (1.0e9 / 35.0), System.nanoTime());
                while (System.nanoTime() < due) {
                    Thread.onSpinWait();
                }
            }
            String status = String.valueOf(RrStatus.get("Frame generation"));
            String support = String.valueOf(RrStatus.get("Frame generation support"));
            fg.stop();
            double wallMs = (System.nanoTime() - t0) / 1.0e6 / frames;
            boolean generating = mode.generated > 0;
            boolean ran = presentedByMod == frames && !status.startsWith("FAIL");
            // The multi-frame query: NGX must report MultiFrameCountMax, and the mode must run with
            // min(mode, max) generated frames (the shim caps it at 3).
            Matcher m = MAX.matcher(support);
            int queriedMax = m.find() ? Integer.parseInt(m.group(1)) : -1;
            int expected = Math.min(mode.generated, Math.min(3, Math.max(1, queriedMax)));
            boolean query = !generating || queriedMax >= 0;
            boolean generated = !generating || status.contains(expected + " generated per real frame");
            boolean pass = ran && query && generated && glError == GL_NO_ERROR;
            String summary = String.format(Locale.ROOT,
                "%s: %s, %dx%d (render %dx%d), %d frames, %d presented by the mod, wall %.2f ms/frame, GL error %s, "
                    + "MultiFrameCountMax %d, expected %d generated per real frame; last status: %s; support: %s",
                pass ? "PASS" : "FAIL", mode, outW, outH, renderW, renderH, frames, presentedByMod, wallMs,
                GlInterop.errorName(glError), queriedMax, generating ? expected : 0, status, support);
            RrStatus.set(label, summary);
            return new Result(pass, summary);
        } catch (Throwable t) {
            fg.stop();
            String summary = "FAIL: " + mode + ": " + t;
            RrStatus.set(label, summary);
            return new Result(false, summary);
        } finally {
            fg.configure(FgSettings.OFF);
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                if (colorTex != 0) glDeleteTextures(colorTex);
                if (finalTex != 0) glDeleteTextures(finalTex);
                if (finalFbo != 0) glDeleteFramebuffers(finalFbo);
                if (sceneFbo != 0) glDeleteFramebuffers(sceneFbo);
                for (int b : buffers) {
                    if (b != 0) glDeleteBuffers(b);
                }
            }
        }
    }

    private static int immutable(ByteBuffer data) {
        int id = glGenBuffers();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, id);
        glBufferStorage(GL_SHADER_STORAGE_BUFFER, data, 0);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        return id;
    }
}
