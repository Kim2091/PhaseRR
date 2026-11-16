package dev.kim2091.photondlssrr.harness;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT24;
import static org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT32;
import static org.lwjgl.opengl.GL30.*;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.gl.DepthUpscale;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Checks {@link DepthUpscale} on window-sized depth textures shaped like Minecraft's main depth: the render
 * rectangle holds a distinct depth per texel and the rest the clear value 1.0. After a resample with the
 * pack's jitter every window pixel must hold the render texel nearest to its unjittered position (pixels
 * whose position falls within 1e-3 of a texel edge may take either neighbour), and the GL state the draw
 * touches must be what it was before. Then times the resample at 2560x1600 and scale 0.5.
 */
final class DepthUpscaleCheck {
    private static final float EDGE = 1.0e-3f;

    private DepthUpscaleCheck() {
    }

    record Case(String name, int format, int width, int height, float scale) {
    }

    static boolean run() {
        List<String> parts = new ArrayList<>();
        boolean pass = true;
        DepthUpscale upscale = null;
        try {
            upscale = new DepthUpscale();
            Case[] cases = {
                new Case("DEPTH32 2560x1600 x0.5", GL_DEPTH_COMPONENT32, 2560, 1600, 0.5f),
                new Case("DEPTH32F 2560x1440 x0.667", GL_DEPTH_COMPONENT32F, 2560, 1440, 0.667f),
                new Case("DEPTH24 1920x1080 x0.58", GL_DEPTH_COMPONENT24, 1920, 1080, 0.58f),
                new Case("DEPTH32 1366x768 x0.333", GL_DEPTH_COMPONENT32, 1366, 768, 0.333f),
            };
            int frame = 1;
            for (Case c : cases) {
                String r = checkCase(upscale, c, frame++);
                pass &= r.startsWith("ok");
                parts.add(c.name() + " " + r);
            }
            String state = checkState(upscale);
            pass &= state.startsWith("ok");
            parts.add("GL state " + state);
            parts.add(timeIt());
        } catch (Throwable t) {
            pass = false;
            parts.add("error: " + t);
        } finally {
            if (upscale != null) {
                upscale.close();
            }
        }
        String summary = (pass ? "PASS: " : "FAIL: ") + String.join("; ", parts);
        RrStatus.set("Depth upscale check", summary);
        return pass;
    }

    private static String checkCase(DepthUpscale upscale, Case c, int frameCounter) {
        int w = c.width();
        int h = c.height();
        int rw = (int) (long) ((float) w * c.scale());
        int rh = (int) (long) ((float) h * c.scale());
        float jx = 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_X, frameCounter);
        float jy = 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_Y, frameCounter);
        FloatBuffer data = MemoryUtil.memAllocFloat(w * h);
        int tex = 0;
        try {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    // Multiples of 2^-22 stay exact in 24-bit and 32-bit depth.
                    data.put(y * w + x, x < rw && y < rh ? (y * rw + x + 1) / 4194304.0f : 1.0f);
                }
            }
            int prevTex = glGetInteger(GL_TEXTURE_BINDING_2D);
            tex = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexImage2D(GL_TEXTURE_2D, 0, c.format(), w, h, 0, GL_DEPTH_COMPONENT, GL_FLOAT, (FloatBuffer) null);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_DEPTH_COMPONENT, GL_FLOAT, data);
            float[] before = read(tex, w, h);
            glBindTexture(GL_TEXTURE_2D, prevTex);

            int[] size = upscale.run(new DepthUpscale.Frame(tex, rw, rh, jx, jy));
            float[] after = read(tex, w, h);
            glBindTexture(GL_TEXTURE_2D, prevTex);
            if (size[0] != w || size[1] != h) {
                return "WRONG size " + size[0] + "x" + size[1];
            }

            float rx = (float) rw / w;
            float ry = (float) rh / h;
            int wrong = 0;
            int edge = 0;
            String firstWrong = null;
            for (int y = 0; y < h; y++) {
                float v = (y + 0.5f) * ry + jy;
                int ty = clamp((int) Math.floor(v), rh - 1);
                boolean edgeY = Math.abs(v - Math.round(v)) < EDGE;
                for (int x = 0; x < w; x++) {
                    float u = (x + 0.5f) * rx + jx;
                    int tx = clamp((int) Math.floor(u), rw - 1);
                    float got = after[y * w + x];
                    if (got == before[ty * w + tx]) {
                        continue;
                    }
                    boolean edgeX = Math.abs(u - Math.round(u)) < EDGE;
                    if ((edgeX || edgeY) && neighbour(before, w, rw, rh, tx, ty, edgeX, edgeY, got)) {
                        edge++;
                        continue;
                    }
                    if (firstWrong == null) {
                        firstWrong = String.format(Locale.ROOT, "(%d,%d) got %.9f want %.9f", x, y, got,
                            before[ty * w + tx]);
                    }
                    wrong++;
                }
            }
            if (wrong > 0) {
                return "WRONG at " + wrong + " pixels, first " + firstWrong;
            }
            return String.format(Locale.ROOT, "ok (render %dx%d, jitter %.3f %.3f, %d edge pixels)", rw, rh, jx, jy,
                edge);
        } finally {
            if (tex != 0) {
                glDeleteTextures(tex);
            }
            MemoryUtil.memFree(data);
        }
    }

    private static boolean neighbour(float[] src, int w, int rw, int rh, int tx, int ty, boolean edgeX, boolean edgeY,
                                     float got) {
        for (int dy = edgeY ? -1 : 0; dy <= (edgeY ? 1 : 0); dy++) {
            for (int dx = edgeX ? -1 : 0; dx <= (edgeX ? 1 : 0); dx++) {
                int x = clamp(tx + dx, rw - 1);
                int y = clamp(ty + dy, rh - 1);
                if (src[y * w + x] == got) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int clamp(int v, int max) {
        return Math.max(0, Math.min(max, v));
    }

    private static float[] read(int tex, int w, int h) {
        FloatBuffer out = MemoryUtil.memAllocFloat(w * h);
        try {
            glBindTexture(GL_TEXTURE_2D, tex);
            glPixelStorei(GL_PACK_ALIGNMENT, 4);
            glGetTexImage(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT, GL_FLOAT, out);
            float[] a = new float[w * h];
            out.get(a);
            return a;
        } finally {
            MemoryUtil.memFree(out);
        }
    }

    /** Sets unusual values for the state the draw changes, resamples, and compares. */
    private static String checkState(DepthUpscale upscale) {
        int tex = glGenTextures();
        int vao = glGenVertexArrays();
        int fbo = glGenFramebuffers();
        try {
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT32, 640, 360, 0, GL_DEPTH_COMPONENT, GL_FLOAT,
                (FloatBuffer) null);
            glBindVertexArray(vao);
            glBindFramebuffer(GL_FRAMEBUFFER, fbo);
            glViewport(3, 5, 77, 99);
            glEnable(GL_SCISSOR_TEST);
            glDisable(GL_DEPTH_TEST);
            glDepthFunc(GL_GEQUAL);
            glDepthMask(false);
            glEnable(GL_CULL_FACE);
            glEnable(GL_BLEND);
            glColorMask(true, false, true, false);
            int[] want = snapshot();
            upscale.run(new DepthUpscale.Frame(tex, 320, 180, 0.25f, -0.25f));
            int[] got = snapshot();
            for (int i = 0; i < want.length; i++) {
                if (want[i] != got[i]) {
                    return "WRONG: value " + i + " was " + want[i] + ", is " + got[i];
                }
            }
            return "ok";
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glBindVertexArray(0);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_CULL_FACE);
            glDisable(GL_BLEND);
            glDepthMask(true);
            glDepthFunc(GL_LESS);
            glColorMask(true, true, true, true);
            glDeleteFramebuffers(fbo);
            glDeleteVertexArrays(vao);
            glDeleteTextures(tex);
        }
    }

    private static int[] snapshot() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer vp = stack.mallocInt(4);
            glGetIntegerv(GL_VIEWPORT, vp);
            ByteBuffer mask = stack.malloc(4);
            glGetBooleanv(GL_COLOR_WRITEMASK, mask);
            return new int[] {
                glGetInteger(GL_CURRENT_PROGRAM_VALUE), glGetInteger(GL_VERTEX_ARRAY_BINDING),
                glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
                glGetInteger(GL_TEXTURE_BINDING_2D), vp.get(0), vp.get(1), vp.get(2), vp.get(3),
                glIsEnabled(GL_SCISSOR_TEST) ? 1 : 0, glIsEnabled(GL_DEPTH_TEST) ? 1 : 0, glGetInteger(GL_DEPTH_FUNC),
                glGetBoolean(GL_DEPTH_WRITEMASK) ? 1 : 0, glIsEnabled(GL_CULL_FACE) ? 1 : 0,
                glIsEnabled(GL_BLEND) ? 1 : 0, mask.get(0), mask.get(1), mask.get(2), mask.get(3),
                glGetError(),
            };
        }
    }

    private static final int GL_CURRENT_PROGRAM_VALUE = org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM;

    /** 250 resamples on a fresh instance; the 240-frame timing window then leaves out the first ten. */
    private static String timeIt() {
        int w = 2560;
        int h = 1600;
        int tex = glGenTextures();
        DepthUpscale upscale = new DepthUpscale();
        try {
            int prevTex = glGetInteger(GL_TEXTURE_BINDING_2D);
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT32, w, h, 0, GL_DEPTH_COMPONENT, GL_FLOAT,
                (FloatBuffer) null);
            glBindTexture(GL_TEXTURE_2D, prevTex);
            for (int i = 0; i < 250; i++) {
                upscale.run(new DepthUpscale.Frame(tex, w / 2, h / 2,
                    0.5f * RrRuntime.r2(RrRuntime.JITTER_A_X, i), 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_Y, i)));
                glFinish();
            }
            return "2560x1600 x0.5 GPU " + upscale.timing.describe() + ", scratch "
                + String.format(Locale.ROOT, "%.1f MB", upscale.scratchBytes() / 1048576.0);
        } finally {
            upscale.close();
            glDeleteTextures(tex);
        }
    }
}
