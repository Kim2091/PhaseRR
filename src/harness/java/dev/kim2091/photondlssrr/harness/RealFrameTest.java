package dev.kim2091.photondlssrr.harness;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL44C.glBufferStorage;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.FrameRequest;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Locale;
import java.util.SplittableRandom;

import org.lwjgl.opengl.GL12;
import org.lwjgl.system.MemoryUtil;

/**
 * Drives {@link RrRuntime#runFrame} the way the Iris hook does, on GL objects shaped like Iris's: an
 * R11G11B10F colortex0 with a noisy scene in the render sub-rectangle, and immutable SSBOs (storage flags
 * 0, like Iris's) holding the guides in the pack's planar layout. With hitDistance the motion/depth buffer
 * has the pack's five planes (motion, depth, specular hit distance, two pack-internal ones) and the frame
 * carries a camera that moves along X; without it the buffer has two planes. Checks GL errors, the
 * handshake, the output and the hit distance status line, and reports RR GPU time.
 */
final class RealFrameTest {
    record Result(boolean pass, String summary) {
    }

    private RealFrameTest() {
    }

    static final int MOTION_DEPTH_PLANES = 5;

    static Result run(RrRuntime rt, String label, int outW, int outH, float scale, int frames, boolean hitDistance) {
        return run(rt, label, outW, outH, scale, frames, hitDistance, false);
    }

    /**
     * With mipChain, colortex0 is shaped like an Iris 1.12 render target on Minecraft's OpenGL backend: every
     * mip level allocated with glTexImage2D and GL_TEXTURE_MAX_LEVEL set, as Minecraft's GlDevice makes it.
     */
    static Result run(RrRuntime rt, String label, int outW, int outH, float scale, int frames, boolean hitDistance,
                      boolean mipChain) {
        int renderW = (int) (long) ((float) outW * scale);
        int renderH = (int) (long) ((float) outH * scale);
        int pixels = renderW * renderH;
        int colorTex = 0;
        int[] buffers = new int[4];
        try {
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                colorTex = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, colorTex);
                int levels = mipChain ? 32 - Integer.numberOfLeadingZeros(Math.max(outW, outH)) : 1;
                for (int level = 0; level < levels; level++) {
                    glTexImage2D(GL_TEXTURE_2D, level, GL_R11F_G11F_B10F, Math.max(1, outW >> level),
                        Math.max(1, outH >> level), 0, GL_RGB, GL_FLOAT, (FloatBuffer) null);
                }
                glTexParameteri(GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, levels - 1);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, mipChain ? GL_NEAREST : GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, mipChain ? GL_NEAREST : GL_LINEAR);

                ByteBuffer normals = MemoryUtil.memAlloc(pixels * 8).order(ByteOrder.nativeOrder());
                ByteBuffer albedo = MemoryUtil.memAlloc(pixels * 8).order(ByteOrder.nativeOrder());
                int planes = hitDistance ? MOTION_DEPTH_PLANES : 2;
                ByteBuffer motionDepth = MemoryUtil.memCalloc(pixels * 4 * planes).order(ByteOrder.nativeOrder());
                short one = Float.floatToFloat16(1.0f);
                short zero = Float.floatToFloat16(0.0f);
                for (int i = 0; i < pixels; i++) {
                    normals.putShort(i * 8, zero).putShort(i * 8 + 2, one).putShort(i * 8 + 4, zero)
                        .putShort(i * 8 + 6, one);
                    albedo.putInt(i * 4, 0xff808080);
                    albedo.putInt(pixels * 4 + i * 4, 0xff0a0a0a);
                    motionDepth.putInt(i * 4, 0);
                    motionDepth.putFloat(pixels * 4 + i * 4, 10.0f);
                    if (hitDistance) {
                        // Sky in the top quarter of the rows, no specular in the next quarter, a 6-block hit below.
                        int row = i / renderW;
                        float hit = row >= renderH * 3 / 4 ? 65504.0f : row >= renderH / 2 ? 0.0f : 6.0f;
                        motionDepth.putFloat(2 * pixels * 4 + i * 4, hit);
                    }
                }
                buffers[0] = immutable(normals);
                buffers[1] = immutable(albedo);
                buffers[2] = immutable(motionDepth);
                buffers[3] = immutable(MemoryUtil.memCalloc(RrFrame.HANDSHAKE_BYTES));
                MemoryUtil.memFree(normals);
                MemoryUtil.memFree(albedo);
                MemoryUtil.memFree(motionDepth);
            }

            SplittableRandom random = new SplittableRandom(26);
            FloatBuffer noisy = MemoryUtil.memAllocFloat(pixels * 3);
            boolean allRan = true;
            int glError = GL_NO_ERROR;
            long t0 = System.nanoTime();
            for (int f = 0; f < frames; f++) {
                for (int i = 0; i < pixels * 3; i += 3) {
                    float v = 0.25f * (float) (random.nextDouble() * 2.0);
                    noisy.put(i, v).put(i + 1, v).put(i + 2, v);
                }
                try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                    glBindTexture(GL_TEXTURE_2D, colorTex);
                    glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, renderW, renderH, GL_RGB, GL_FLOAT, noisy);
                }
                allRan &= rt.runFrame(new FrameRequest(colorTex, outW, outH, renderW, renderH, scale, buffers[0],
                    buffers[1], buffers[2], buffers[3], f, f == 0, hitDistance,
                    hitDistance ? camera(f, (float) renderW / renderH) : null));
                int e = GlInterop.drainErrors();
                if (e != GL_NO_ERROR && glError == GL_NO_ERROR) {
                    glError = e;
                }
            }
            glFinish();
            double wallMs = (System.nanoTime() - t0) / 1.0e6 / frames;
            MemoryUtil.memFree(noisy);

            int[] handshake = new int[4];
            float[] center;
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                glBindBuffer(GL_COPY_READ_BUFFER_COMPAT, buffers[3]);
                IntBuffer hs = MemoryUtil.memAllocInt(4);
                glGetBufferSubData(GL_COPY_READ_BUFFER_COMPAT, 0, hs);
                hs.get(handshake);
                MemoryUtil.memFree(hs);
                int fbo = glGenFramebuffers();
                glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
                glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, colorTex, 0);
                center = GlInterop.readPixel(fbo, outW / 2, outH / 2);
                glDeleteFramebuffers(fbo);
            }
            boolean handshakeOk = handshake[0] == RrFrame.HANDSHAKE_MAGIC && handshake[1] == frames - 1
                && handshake[2] == renderW && handshake[3] == renderH;
            boolean outputOk = Float.isFinite(center[0]) && center[0] > 0.1f && center[0] < 0.5f;
            String hitStatus = String.valueOf(RrStatus.get("Hit distance"));
            boolean hitOk = hitStatus.startsWith(hitDistance ? "yes" : "no");
            String timing = rt.liveFrame() == null ? "n/a" : rt.liveFrame().timing().describe();
            boolean pass = allRan && glError == GL_NO_ERROR && handshakeOk && outputOk && hitOk;
            String summary = String.format(Locale.ROOT,
                "%s: %s, render %dx%d -> output %dx%d, %d frames; RR GPU time %s; wall %.2f ms/frame; "
                    + "GL error %s; handshake %08x/%d/%d/%d; output centre %.3f (input mean 0.25); hit distance %s",
                pass ? "PASS" : "FAIL", label, renderW, renderH, outW, outH, frames, timing, wallMs,
                GlInterop.errorName(glError), handshake[0], handshake[1], handshake[2], handshake[3], center[0],
                hitStatus);
            RrStatus.set("Real-frame test " + label, summary);
            return new Result(pass, summary);
        } finally {
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                if (colorTex != 0) glDeleteTextures(colorTex);
                for (int b : buffers) {
                    if (b != 0) glDeleteBuffers(b);
                }
            }
        }
    }

    /** An identity view and a 70-degree GL perspective, with the camera 0.1 blocks further along X each frame. */
    static CameraView camera(int frame, float aspect) {
        float[] view = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
        float near = 0.05f;
        float far = 1024.0f;
        float f = (float) (1.0 / Math.tan(Math.toRadians(70.0) / 2.0));
        float[] projection = {f / aspect, 0, 0, 0, 0, f, 0, 0, 0, 0, (far + near) / (near - far), -1, 0, 0,
            2.0f * far * near / (near - far), 0};
        return new CameraView(view, projection, 1.0e6 + 0.1 * frame, 64.0, -2.0e5);
    }

    private static final int GL_COPY_READ_BUFFER_COMPAT = 0x8F36;

    private static int immutable(ByteBuffer data) {
        int id = glGenBuffers();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, id);
        glBufferStorage(GL_SHADER_STORAGE_BUFFER, data, 0);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        return id;
    }
}
