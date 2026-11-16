package dev.kim2091.photondlssrr.gl;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.GL_TEXTURE_COMPARE_MODE;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL33.GL_SAMPLER_BINDING;
import static org.lwjgl.opengl.GL33.GL_TIMESTAMP;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL33.glGetQueryObjectui64;
import static org.lwjgl.opengl.GL33.glQueryCounter;

import dev.kim2091.photondlssrr.rr.RrTiming;

import java.nio.IntBuffer;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.opengl.KHRDebug;
import org.lwjgl.system.MemoryStack;

/**
 * Resamples the render rectangle of a window-sized depth texture over the whole texture. A pack that
 * rasterises into the lower-left renderWidth x renderHeight rectangle, with every position shifted by the
 * frame's jitter, leaves window-mapped consumers of that depth (effects drawn after Iris's final pass)
 * reading the wrong point outside and inside the rectangle. After the resample, window pixel p holds the
 * depth of the render sample nearest to p's unjittered position, which is where the upscaled image shows
 * that surface.
 *
 * The rectangle is first copied into a scratch texture of the same format, because a draw cannot read the
 * depth it writes. The draw writes gl_FragDepth with the depth test set to always pass, so the values are
 * the pack's own, never blended or filtered. Every piece of GL state it changes is put back.
 */
public final class DepthUpscale implements AutoCloseable {
    private static final String VERTEX = """
        #version 330 core
        void main() {
            vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
        """;

    // Render sample i covers [i, i + 1) in render pixels; its centre shows the surface whose unjittered
    // position is i + 0.5 - jitter. The nearest sample to an unjittered position u is floor(u + jitter).
    private static final String FRAGMENT = """
        #version 330 core
        uniform sampler2D renderDepth;
        uniform vec2 renderPerWindow;
        uniform vec2 jitterPx;
        uniform ivec2 renderMax;
        void main() {
            vec2 u = gl_FragCoord.xy * renderPerWindow + jitterPx;
            ivec2 texel = clamp(ivec2(floor(u)), ivec2(0), renderMax);
            gl_FragDepth = texelFetch(renderDepth, texel, 0).r;
        }
        """;

    private static final String DEBUG_GROUP = "PhaseRR full-window depth";

    /** One resample: the depth texture, the pack's render rectangle and the frame's jitter in render pixels. */
    public record Frame(int depthTexture, int renderWidth, int renderHeight, float jitterX, float jitterY) {
    }

    private final boolean debugGroups;
    private final int program;
    private final int uRenderDepth;
    private final int uRenderPerWindow;
    private final int uJitter;
    private final int uRenderMax;
    private final int vao;
    private final int targetFbo;
    private final int scratchFbo;
    private final int[] queries = new int[4];
    private final boolean[] queryPending = new boolean[2];
    private int querySlot;

    private int scratch;
    private int scratchFormat;
    private int scratchWidth;
    private int scratchHeight;
    private int checkedTexture;
    private int checkedFormat;
    private int checkedWidth;
    private int checkedHeight;

    public final RrTiming timing = new RrTiming(240);

    /** Compiles the program and creates the GL objects; throws when the context lacks what it needs. */
    public DepthUpscale() {
        GLCapabilities caps = GL.getCapabilities();
        if (!caps.OpenGL42 && !caps.GL_ARB_texture_storage) {
            throw new IllegalStateException("needs OpenGL 4.2 or GL_ARB_texture_storage for the scratch depth");
        }
        debugGroups = caps.OpenGL43 || caps.GL_KHR_debug;
        int vs = 0;
        int fs = 0;
        int prog = 0;
        try (SavedState saved = new SavedState()) {
            vs = compile(GL_VERTEX_SHADER, VERTEX);
            fs = compile(GL_FRAGMENT_SHADER, FRAGMENT);
            prog = glCreateProgram();
            glAttachShader(prog, vs);
            glAttachShader(prog, fs);
            glLinkProgram(prog);
            if (glGetProgrami(prog, GL_LINK_STATUS) != GL_TRUE) {
                throw new IllegalStateException("depth upscale program did not link: " + glGetProgramInfoLog(prog));
            }
        } catch (RuntimeException e) {
            if (prog != 0) glDeleteProgram(prog);
            throw e;
        } finally {
            if (vs != 0) glDeleteShader(vs);
            if (fs != 0) glDeleteShader(fs);
        }
        program = prog;
        uRenderDepth = glGetUniformLocation(prog, "renderDepth");
        uRenderPerWindow = glGetUniformLocation(prog, "renderPerWindow");
        uJitter = glGetUniformLocation(prog, "jitterPx");
        uRenderMax = glGetUniformLocation(prog, "renderMax");
        vao = glGenVertexArrays();
        targetFbo = glGenFramebuffers();
        scratchFbo = glGenFramebuffers();
        for (int i = 0; i < queries.length; i++) {
            queries[i] = GL15.glGenQueries();
        }
    }

    /**
     * Resamples the frame's render rectangle over its whole depth texture. Returns the texture's size as
     * {width, height}. Throws on a GL error or an unusable texture; the texture is then unchanged or holds
     * a partial write of the pack's own depth values.
     */
    public int[] run(Frame f) {
        int[] size;
        try (SavedState saved = new SavedState()) {
            // An error other GL code left pending is not this resample's; clear it so the check below is ours.
            GlInterop.drainErrors();
            if (debugGroups) {
                KHRDebug.glPushDebugGroup(KHRDebug.GL_DEBUG_SOURCE_APPLICATION, 0, DEBUG_GROUP);
            }
            try {
                size = draw(f);
            } finally {
                if (debugGroups) {
                    KHRDebug.glPopDebugGroup();
                }
            }
            int e = GlInterop.drainErrors();
            if (e != GL_NO_ERROR) {
                throw new IllegalStateException("GL error " + GlInterop.errorName(e) + " in the depth resample");
            }
        }
        return size;
    }

    private int[] draw(Frame f) {
        int slot = querySlot;
        querySlot ^= 1;
        if (queryPending[slot]) {
            readQuery(slot);
        }

        glBindTexture(GL_TEXTURE_2D, f.depthTexture());
        int format = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
        int width = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        int height = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        if (!isDepthFormat(format)) {
            throw new IllegalStateException("texture " + f.depthTexture() + " is not a depth texture (internal format 0x"
                + Integer.toHexString(format) + ")");
        }
        if (f.renderWidth() <= 0 || f.renderHeight() <= 0 || f.renderWidth() > width || f.renderHeight() > height) {
            throw new IllegalStateException("render rectangle " + f.renderWidth() + "x" + f.renderHeight()
                + " does not fit the depth texture " + width + "x" + height);
        }
        ensureScratch(format, f.renderWidth(), f.renderHeight());

        glQueryCounter(queries[2 * slot], GL_TIMESTAMP);

        glBindFramebuffer(GL_READ_FRAMEBUFFER, targetFbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, f.depthTexture(), 0);
        glDrawBuffer(GL_NONE);
        glReadBuffer(GL_NONE);
        if (f.depthTexture() != checkedTexture || format != checkedFormat || width != checkedWidth
            || height != checkedHeight) {
            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
                throw new IllegalStateException("depth framebuffer incomplete, status 0x" + Integer.toHexString(status));
            }
            checkedTexture = f.depthTexture();
            checkedFormat = format;
            checkedWidth = width;
            checkedHeight = height;
        }

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, scratchFbo);
        glBlitFramebuffer(0, 0, f.renderWidth(), f.renderHeight(), 0, 0, f.renderWidth(), f.renderHeight(),
            GL_DEPTH_BUFFER_BIT, GL_NEAREST);

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targetFbo);
        glViewport(0, 0, width, height);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        for (int i = 0; i < SavedState.CLIP_DISTANCES; i++) {
            glDisable(GL_CLIP_DISTANCE0 + i);
        }
        glUseProgram(program);
        int unit = activeUnit();
        glUniform1i(uRenderDepth, unit);
        glUniform2f(uRenderPerWindow, (float) f.renderWidth() / width, (float) f.renderHeight() / height);
        glUniform2f(uJitter, f.jitterX(), f.jitterY());
        glUniform2i(uRenderMax, f.renderWidth() - 1, f.renderHeight() - 1);
        glBindSampler(unit, 0);
        glBindTexture(GL_TEXTURE_2D, scratch);
        glBindVertexArray(vao);
        glDrawArrays(GL_TRIANGLES, 0, 3);

        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
        glQueryCounter(queries[2 * slot + 1], GL_TIMESTAMP);
        queryPending[slot] = true;
        return new int[] {width, height};
    }

    private void readQuery(int slot) {
        if (GL15.glGetQueryObjecti(queries[2 * slot + 1], GL15.GL_QUERY_RESULT_AVAILABLE) == GL_FALSE) {
            return;
        }
        long start = glGetQueryObjectui64(queries[2 * slot], GL15.GL_QUERY_RESULT);
        long end = glGetQueryObjectui64(queries[2 * slot + 1], GL15.GL_QUERY_RESULT);
        queryPending[slot] = false;
        if (end >= start) {
            timing.add((float) ((end - start) / 1.0e6));
        }
    }

    private void ensureScratch(int format, int width, int height) {
        if (scratch != 0 && format == scratchFormat && width == scratchWidth && height == scratchHeight) {
            return;
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, scratchFbo);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, 0, 0);
        if (scratch != 0) {
            glDeleteTextures(scratch);
            scratch = 0;
        }
        int tex = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, tex);
        GL42C.glTexStorage2D(GL_TEXTURE_2D, 1, format, width, height);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE, GL_NONE);
        scratch = tex;
        scratchFormat = format;
        scratchWidth = width;
        scratchHeight = height;
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, tex, 0);
        glDrawBuffer(GL_NONE);
        glReadBuffer(GL_NONE);
        int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("scratch depth framebuffer incomplete, status 0x"
                + Integer.toHexString(status));
        }
    }

    /** Bytes of the scratch copy. */
    public long scratchBytes() {
        return scratch == 0 ? 0 : (long) scratchWidth * scratchHeight * bytesPerTexel(scratchFormat);
    }

    @Override
    public void close() {
        try (SavedState saved = new SavedState()) {
            if (scratch != 0) glDeleteTextures(scratch);
            glDeleteFramebuffers(targetFbo);
            glDeleteFramebuffers(scratchFbo);
            glDeleteVertexArrays(vao);
            glDeleteProgram(program);
            for (int q : queries) {
                GL15.glDeleteQueries(q);
            }
        }
        scratch = 0;
    }

    private static int compile(int type, String source) {
        int shader = glCreateShader(type);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException("depth upscale shader did not compile: " + log);
        }
        return shader;
    }

    private static int activeUnit() {
        return glGetInteger(GL13.GL_ACTIVE_TEXTURE) - GL13.GL_TEXTURE0;
    }

    static boolean isDepthFormat(int format) {
        return bytesPerTexel(format) > 0;
    }

    private static int bytesPerTexel(int format) {
        return switch (format) {
            case org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT16 -> 2;
            case org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT24, org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT32,
                 GL_DEPTH_COMPONENT32F, GL_DEPTH24_STENCIL8 -> 4;
            case GL_DEPTH32F_STENCIL8 -> 8;
            default -> 0;
        };
    }

    /**
     * The interop state plus what the draw changes: program, vertex array, viewport, depth test, function
     * and mask, stencil test, culling, blending, polygon mode, clip distances and the sampler on the active
     * unit.
     */
    static final class SavedState implements AutoCloseable {
        static final int CLIP_DISTANCES = 8;

        private final GlInterop.SavedState interop;
        private final int program;
        private final int vertexArray;
        private final int[] viewport = new int[4];
        private final boolean depthTest;
        private final int depthFunc;
        private final boolean depthMask;
        private final boolean stencilTest;
        private final boolean cullFace;
        private final boolean blend;
        private final int polygonMode;
        private final boolean[] clipDistance = new boolean[CLIP_DISTANCES];
        private final int unit;
        private final int sampler;

        SavedState() {
            program = glGetInteger(GL_CURRENT_PROGRAM);
            vertexArray = glGetInteger(GL_VERTEX_ARRAY_BINDING);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IntBuffer vp = stack.mallocInt(4);
                glGetIntegerv(GL_VIEWPORT, vp);
                vp.get(viewport);
                IntBuffer pm = stack.mallocInt(2);
                glGetIntegerv(GL_POLYGON_MODE, pm);
                polygonMode = pm.get(0);
            }
            depthTest = glIsEnabled(GL_DEPTH_TEST);
            depthFunc = glGetInteger(GL_DEPTH_FUNC);
            depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
            stencilTest = glIsEnabled(GL_STENCIL_TEST);
            cullFace = glIsEnabled(GL_CULL_FACE);
            blend = glIsEnabled(GL_BLEND);
            for (int i = 0; i < CLIP_DISTANCES; i++) {
                clipDistance[i] = glIsEnabled(GL_CLIP_DISTANCE0 + i);
            }
            unit = activeUnit();
            sampler = glGetInteger(GL_SAMPLER_BINDING);
            interop = new GlInterop.SavedState();
        }

        @Override
        public void close() {
            glUseProgram(program);
            glBindVertexArray(vertexArray);
            glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            set(GL_DEPTH_TEST, depthTest);
            glDepthFunc(depthFunc);
            glDepthMask(depthMask);
            set(GL_STENCIL_TEST, stencilTest);
            set(GL_CULL_FACE, cullFace);
            set(GL_BLEND, blend);
            glPolygonMode(GL_FRONT_AND_BACK, polygonMode);
            for (int i = 0; i < CLIP_DISTANCES; i++) {
                set(GL_CLIP_DISTANCE0 + i, clipDistance[i]);
            }
            glBindSampler(unit, sampler);
            interop.close();
        }

        private static void set(int cap, boolean on) {
            if (on) {
                glEnable(cap);
            } else {
                glDisable(cap);
            }
        }
    }
}
