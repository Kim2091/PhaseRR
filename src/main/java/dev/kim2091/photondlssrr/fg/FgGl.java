package dev.kim2091.photondlssrr.fg;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL15C.GL_READ_ONLY;
import static org.lwjgl.opengl.GL15C.GL_WRITE_ONLY;
import static org.lwjgl.opengl.GL20C.*;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL32C.glGetInteger64i;
import static org.lwjgl.opengl.GL42C.*;
import static org.lwjgl.opengl.GL43C.*;

import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.vk.SharedImage;

/**
 * The GL work of frame generation: the colour copies into the shared images, the pass that turns the
 * pack's guide buffer into DLSS-G's depth and motion, and the pass that builds the UI image. Every input of
 * DLSS-G is stored upright (row 0 at the top), as NGX reads images. All GL state the passes change is put
 * back.
 */
final class FgGl implements AutoCloseable {
    // Plane 0 of the guide buffer holds the motion (two halves, render pixels, current to previous, in GL's
    // bottom-up rows); plane 1 the linear view depth. Depth becomes the window depth of the frame's own
    // projection, so it matches the matrices DLSS-G gets.
    private static final String GUIDES = """
        #version 430
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(std430, binding = 0) readonly buffer Guides { uint words[]; };
        layout(r32f, binding = 0) uniform writeonly image2D depthOut;
        layout(rg16f, binding = 1) uniform writeonly image2D motionOut;
        uniform ivec2 size;
        uniform float projZ;
        uniform float projW;
        uniform vec2 motionSign;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (p.x >= size.x || p.y >= size.y) {
                return;
            }
            uint i = uint(p.y * size.x + p.x);
            uint plane = uint(size.x * size.y);
            vec2 motion = unpackHalf2x16(words[i]);
            float linear = uintBitsToFloat(words[plane + i]);
            float depth = 1.0;
            if (linear > 0.0 && linear < 65000.0) {
                depth = clamp(0.5 * (projW - projZ * linear) / linear + 0.5, 0.0, 1.0);
            }
            ivec2 q = ivec2(p.x, size.y - 1 - p.y);
            imageStore(depthOut, q, vec4(depth));
            imageStore(motionOut, q, vec4(motion * motionSign, 0.0, 0.0));
        }
        """;

    // A pixel the GUI changed is UI with alpha 1 and the final colour, so final = ui + (1 - a) * hudless holds.
    private static final String UI = """
        #version 430
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(rgba8, binding = 0) uniform readonly image2D colorIn;
        layout(rgba8, binding = 1) uniform readonly image2D hudlessIn;
        layout(rgba8, binding = 2) uniform writeonly image2D uiOut;
        uniform ivec2 size;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (p.x >= size.x || p.y >= size.y) {
                return;
            }
            vec4 c = imageLoad(colorIn, p);
            vec4 h = imageLoad(hudlessIn, p);
            vec3 d = abs(c.rgb - h.rgb);
            bool ui = max(d.r, max(d.g, d.b)) > 0.5 / 255.0;
            imageStore(uiOut, p, ui ? vec4(c.rgb, 1.0) : vec4(0.0));
        }
        """;

    // One of DLSS-G's guide images as a picture of the window's size. Motion: the direction is the hue (red:
    // the previous position is to the right, cyan: to the left, green: below, violet: above), the brightness
    // log2(1 + pixels) / 6, so still is black and 63 pixels full. Depth: white at the camera, black 4096
    // blocks away, the sky (depth 1) dark blue.
    private static final String VIEW = """
        #version 430
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(r32f, binding = 0) uniform readonly image2D depthIn;
        layout(rg16f, binding = 1) uniform readonly image2D motionIn;
        layout(rgba8, binding = 2) uniform writeonly image2D colorOut;
        uniform ivec2 size;
        uniform ivec2 guideSize;
        uniform int mode;
        uniform float nearPlane;
        vec3 hue(float h) {
            return clamp(abs(fract(h + vec3(0.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0) - 1.0, 0.0, 1.0);
        }
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (p.x >= size.x || p.y >= size.y) {
                return;
            }
            ivec2 q = min(ivec2((vec2(p) + 0.5) * vec2(guideSize) / vec2(size)), guideSize - 1);
            vec3 c;
            if (mode == 0) {
                vec2 m = imageLoad(motionIn, q).xy;
                float len = length(m);
                if (isnan(len) || isinf(len)) {
                    c = vec3(1.0);
                } else if (len < 1e-6) {
                    c = vec3(0.0);
                } else {
                    c = hue(atan(m.y, m.x) / 6.2831853) * clamp(log2(1.0 + len) / 6.0, 0.0, 1.0);
                }
            } else {
                float d = imageLoad(depthIn, q).x;
                if (d >= 1.0) {
                    c = vec3(0.0, 0.0, 0.35);
                } else {
                    float blocks = nearPlane / max(1.0 - d, 1e-12);
                    c = vec3(clamp(1.0 - log2(1.0 + blocks) / 12.0, 0.0, 1.0));
                }
            }
            imageStore(colorOut, p, vec4(c, 1.0));
        }
        """;

    private final int guides;
    private final int guidesSize;
    private final int guidesProjZ;
    private final int guidesProjW;
    private final int guidesMotionSign;
    private final int ui;
    private final int uiSize;
    private final int srcFbo;
    private final int view;
    private final int viewSize;
    private final int viewGuideSize;
    private final int viewMode;
    private final int viewNear;

    FgGl() {
        int g = 0;
        int u = 0;
        int v = 0;
        try {
            g = program(GUIDES, "guides");
            u = program(UI, "UI");
            v = program(VIEW, "debug view");
        } catch (RuntimeException e) {
            if (g != 0) glDeleteProgram(g);
            if (u != 0) glDeleteProgram(u);
            throw e;
        }
        guides = g;
        ui = u;
        view = v;
        viewSize = glGetUniformLocation(v, "size");
        viewGuideSize = glGetUniformLocation(v, "guideSize");
        viewMode = glGetUniformLocation(v, "mode");
        viewNear = glGetUniformLocation(v, "nearPlane");
        guidesSize = glGetUniformLocation(g, "size");
        guidesProjZ = glGetUniformLocation(g, "projZ");
        guidesProjW = glGetUniformLocation(g, "projW");
        guidesMotionSign = glGetUniformLocation(g, "motionSign");
        uiSize = glGetUniformLocation(u, "size");
        srcFbo = glGenFramebuffers();
    }

    private static int program(String source, String name) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
                throw new IllegalStateException("frame generation " + name + " shader did not compile: "
                    + glGetShaderInfoLog(shader));
            }
            int prog = glCreateProgram();
            glAttachShader(prog, shader);
            glLinkProgram(prog);
            if (glGetProgrami(prog, GL_LINK_STATUS) != GL_TRUE) {
                String log = glGetProgramInfoLog(prog);
                glDeleteProgram(prog);
                throw new IllegalStateException("frame generation " + name + " program did not link: " + log);
            }
            return prog;
        } finally {
            glDeleteShader(shader);
        }
    }

    /** Copies a GL colour texture into a shared image of the same size, turned upright. */
    void copyUpright(int texture, SharedImage dst) {
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, srcFbo);
            glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, dst.glFramebuffer);
            glColorMask(true, true, true, true);
            glBlitFramebuffer(0, 0, dst.width, dst.height, 0, dst.height, dst.width, 0, GL_COLOR_BUFFER_BIT,
                GL_NEAREST);
            glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);
        }
    }

    /**
     * Writes DLSS-G's depth and motion from the pack's guide buffer. projZ and projW are elements 10 and 14
     * of the column-major projection; motionSign multiplies the upright motion.
     */
    void guides(int guideBuffer, SharedImage depth, SharedImage motion, float projZ, float projW, float signX,
                float signY) {
        try (ComputeState saved = new ComputeState()) {
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
            glUseProgram(guides);
            glUniform2i(guidesSize, depth.width, depth.height);
            glUniform1f(guidesProjZ, projZ);
            glUniform1f(guidesProjW, projW);
            glUniform2f(guidesMotionSign, signX, signY);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, guideBuffer);
            glBindImageTexture(0, depth.glTexture, 0, false, 0, GL_WRITE_ONLY, GL_R32F);
            glBindImageTexture(1, motion.glTexture, 0, false, 0, GL_WRITE_ONLY, GL_RG16F);
            glDispatchCompute((depth.width + 15) / 16, (depth.height + 15) / 16, 1);
            glMemoryBarrier(GL_ALL_BARRIER_BITS);
        }
    }

    /** Builds the UI image from the final and the HUD-less colour. */
    void ui(SharedImage color, SharedImage hudless, SharedImage out) {
        try (ComputeState saved = new ComputeState()) {
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            glUseProgram(ui);
            glUniform2i(uiSize, out.width, out.height);
            glBindImageTexture(0, color.glTexture, 0, false, 0, GL_READ_ONLY, GL_RGBA8);
            glBindImageTexture(1, hudless.glTexture, 0, false, 0, GL_READ_ONLY, GL_RGBA8);
            glBindImageTexture(2, out.glTexture, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
            glDispatchCompute((out.width + 15) / 16, (out.height + 15) / 16, 1);
            glMemoryBarrier(GL_ALL_BARRIER_BITS);
        }
    }

    /** Debug view: draws the motion (depthView false) or depth image over out. near is the near plane in blocks. */
    void viewGuides(SharedImage depth, SharedImage motion, SharedImage out, boolean depthView, float near) {
        try (ComputeState saved = new ComputeState()) {
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
            glUseProgram(view);
            glUniform2i(viewSize, out.width, out.height);
            glUniform2i(viewGuideSize, depth.width, depth.height);
            glUniform1i(viewMode, depthView ? 1 : 0);
            glUniform1f(viewNear, near);
            glBindImageTexture(0, depth.glTexture, 0, false, 0, GL_READ_ONLY, GL_R32F);
            glBindImageTexture(1, motion.glTexture, 0, false, 0, GL_READ_ONLY, GL_RG16F);
            glBindImageTexture(2, out.glTexture, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
            glDispatchCompute((out.width + 15) / 16, (out.height + 15) / 16, 1);
            glMemoryBarrier(GL_ALL_BARRIER_BITS);
        }
    }

    /** Debug view: copies one shared image over another of the same size. */
    void copy(SharedImage src, SharedImage dst) {
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, src.glFramebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, dst.glFramebuffer);
            glColorMask(true, true, true, true);
            glBlitFramebuffer(0, 0, src.width, src.height, 0, 0, dst.width, dst.height, GL_COLOR_BUFFER_BIT,
                GL_NEAREST);
        }
    }

    /**
     * Reads single texels of the depth and motion images DLSS-G gets: depthOut[i] and motionOut[2i],
     * motionOut[2i + 1] at column xs[i], row ys[i] (from the top). It waits for the GPU, so it is for the
     * input check only.
     */
    void sample(SharedImage depth, SharedImage motion, int[] xs, int[] ys, float[] depthOut, float[] motionOut) {
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT);
            org.lwjgl.opengl.GL15C.glBindBuffer(org.lwjgl.opengl.GL21C.GL_PIXEL_PACK_BUFFER, 0);
            glPixelStorei(GL_PACK_ROW_LENGTH, 0);
            glPixelStorei(GL_PACK_SKIP_ROWS, 0);
            glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_PACK_ALIGNMENT, 4);
            float[] one = new float[1];
            float[] two = new float[2];
            glBindFramebuffer(GL_READ_FRAMEBUFFER, depth.glFramebuffer);
            for (int i = 0; i < xs.length; i++) {
                glReadPixels(xs[i], ys[i], 1, 1, GL_RED, GL_FLOAT, one);
                depthOut[i] = one[0];
            }
            glBindFramebuffer(GL_READ_FRAMEBUFFER, motion.glFramebuffer);
            for (int i = 0; i < xs.length; i++) {
                glReadPixels(xs[i], ys[i], 1, 1, GL_RG, GL_FLOAT, two);
                motionOut[2 * i] = two[0];
                motionOut[2 * i + 1] = two[1];
            }
        }
    }

    @Override
    public void close() {
        glDeleteProgram(guides);
        glDeleteProgram(ui);
        glDeleteProgram(view);
        glDeleteFramebuffers(srcFbo);
    }

    /** The program, storage buffer binding 0 and image units 0 to 2, captured and put back exactly. */
    private static final class ComputeState implements AutoCloseable {
        private static final int UNITS = 3;
        private final int program;
        private final int genericStorage;
        private final int storage;
        private final long storageStart;
        private final long storageSize;
        private final int[] name = new int[UNITS];
        private final int[] level = new int[UNITS];
        private final boolean[] layered = new boolean[UNITS];
        private final int[] layer = new int[UNITS];
        private final int[] access = new int[UNITS];
        private final int[] format = new int[UNITS];

        ComputeState() {
            program = glGetInteger(GL_CURRENT_PROGRAM);
            genericStorage = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
            storage = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0);
            storageStart = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, 0);
            storageSize = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, 0);
            for (int i = 0; i < UNITS; i++) {
                name[i] = glGetIntegeri(GL_IMAGE_BINDING_NAME, i);
                level[i] = glGetIntegeri(GL_IMAGE_BINDING_LEVEL, i);
                layered[i] = glGetIntegeri(GL_IMAGE_BINDING_LAYERED, i) != 0;
                layer[i] = glGetIntegeri(GL_IMAGE_BINDING_LAYER, i);
                access[i] = glGetIntegeri(GL_IMAGE_BINDING_ACCESS, i);
                format[i] = glGetIntegeri(GL_IMAGE_BINDING_FORMAT, i);
            }
        }

        @Override
        public void close() {
            glUseProgram(program);
            if (storage != 0 && storageSize > 0) {
                glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, storage, storageStart, storageSize);
            } else {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, storage);
            }
            org.lwjgl.opengl.GL15C.glBindBuffer(GL_SHADER_STORAGE_BUFFER, genericStorage);
            for (int i = 0; i < UNITS; i++) {
                glBindImageTexture(i, name[i], level[i], layered[i], layer[i], access[i],
                    format[i] == 0 ? GL_R8 : format[i]);
            }
        }
    }
}
