package dev.kim2091.photondlssrr.rr;

import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.GL_COPY_READ_BUFFER;
import static org.lwjgl.opengl.GL31.GL_COPY_WRITE_BUFFER;
import static org.lwjgl.opengl.GL31.glCopyBufferSubData;
import static org.lwjgl.opengl.GL42C.GL_PIXEL_BUFFER_BARRIER_BIT;
import static org.lwjgl.opengl.GL42C.glMemoryBarrier;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.vk.Barriers;
import dev.kim2091.photondlssrr.vk.SharedImage;
import dev.kim2091.photondlssrr.vk.SharedSemaphore;
import dev.kim2091.photondlssrr.vk.VkContext;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

/**
 * DLSS-RR on one real frame, independent of Iris. GL copies the colour sub-rectangle and the guide
 * buffers into shared images and signals; Vulkan runs RR and signals back; GL copies the output into the
 * destination texture and writes the handshake. All waits are on the GPU; the CPU only waits for the
 * previous frame's submit, which has finished long before.
 */
public final class RrFrame implements AutoCloseable {
    /** Value the pack's rr_buffers.glsl checks in the handshake buffer. */
    public static final int HANDSHAKE_MAGIC = 0x52523031;
    public static final int HANDSHAKE_BYTES = 16;

    /**
     * GL objects of one frame. Buffers are planar, with a row length equal to the render width. With
     * hasHitDistance the motion/depth buffer holds a third plane, the specular hit distance; with
     * hasChangeMask a fourth, the changed-surface mask RR takes as its bias-current-colour mask.
     */
    public record Sources(int colorTexture, int normalBuffer, int albedoBuffer, int motionDepthBuffer,
                          int handshakeBuffer, int outputTexture, boolean hasHitDistance, boolean hasChangeMask) {
        public Sources(int colorTexture, int normalBuffer, int albedoBuffer, int motionDepthBuffer,
                       int handshakeBuffer, int outputTexture, boolean hasHitDistance) {
            this(colorTexture, normalBuffer, albedoBuffer, motionDepthBuffer, handshakeBuffer, outputTexture,
                hasHitDistance, false);
        }
    }

    /**
     * Per-frame values. Jitter is in render pixels. worldToView and viewToClip are the matrices NGX gets
     * with the hit distance; null leaves the hit distance unbound.
     */
    public record Params(int frameCounter, float jitterX, float jitterY, boolean reset, float frameTimeMs,
                         float[] worldToView, float[] viewToClip) {
    }

    private final VkContext vk;
    private final Ngx ngx;
    private final SharedSemaphore glDone;
    private final SharedSemaphore vkDone;

    public final int renderWidth;
    public final int renderHeight;
    public final int outputWidth;
    public final int outputHeight;
    public final int mode;
    /** The preset asked for, and the one the feature was created with: Default after a fallback. */
    public final RrPreset requestedPreset;
    public final RrPreset preset;
    /** Why the requested preset was dropped for Default, or null. */
    public final String presetFallback;

    private final List<SharedImage> images = new ArrayList<>();
    private final SharedImage color;
    private final SharedImage normals;
    private final SharedImage diffuse;
    private final SharedImage specular;
    private final SharedImage motion;
    private final SharedImage depth;
    private final SharedImage hitDistance;
    private final SharedImage changeMask;
    private final SharedImage output;
    private final SharedImage[] inputs;
    private final int[] glTextures;
    private final int[] signalLayouts;
    private final int[] waitLayouts;

    private final int srcFbo;
    private final int dstFbo;
    private final int handshakeStaging;
    private long queryPool = VK_NULL_HANDLE;
    private boolean queryWritten;
    private boolean featureCreated;
    private final long sharedBytes;

    private final RrTiming timing = new RrTiming(240);

    public RrFrame(VkContext vk, Ngx ngx, SharedSemaphore glDone, SharedSemaphore vkDone, int renderWidth,
                   int renderHeight, int outputWidth, int outputHeight, int mode, RrPreset requestedPreset) {
        this.vk = vk;
        this.ngx = ngx;
        this.glDone = glDone;
        this.vkDone = vkDone;
        this.renderWidth = renderWidth;
        this.renderHeight = renderHeight;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.mode = mode;
        this.requestedPreset = requestedPreset;
        int fboA = 0;
        int fboB = 0;
        int staging = 0;
        try {
            color = add(new SharedImage(vk, "rr-color", SharedImage.Format.RGBA16F, renderWidth, renderHeight));
            normals = add(new SharedImage(vk, "rr-normals", SharedImage.Format.RGBA16F, renderWidth, renderHeight));
            diffuse = add(new SharedImage(vk, "rr-diffuse", SharedImage.Format.RGBA8, renderWidth, renderHeight));
            specular = add(new SharedImage(vk, "rr-specular", SharedImage.Format.RGBA8, renderWidth, renderHeight));
            motion = add(new SharedImage(vk, "rr-motion", SharedImage.Format.RG16F, renderWidth, renderHeight));
            depth = add(new SharedImage(vk, "rr-depth", SharedImage.Format.R32F, renderWidth, renderHeight));
            hitDistance = add(new SharedImage(vk, "rr-hitdist", SharedImage.Format.R32F, renderWidth, renderHeight));
            changeMask = add(new SharedImage(vk, "rr-changemask", SharedImage.Format.R32F, renderWidth, renderHeight));
            output = add(new SharedImage(vk, "rr-output", SharedImage.Format.RGBA16F, outputWidth, outputHeight));
            inputs = new SharedImage[] {color, normals, diffuse, specular, motion, depth, hitDistance, changeMask};

            glTextures = new int[inputs.length + 1];
            signalLayouts = new int[inputs.length + 1];
            waitLayouts = new int[inputs.length + 1];
            for (int i = 0; i < inputs.length; i++) {
                glTextures[i] = inputs[i].glTexture;
                signalLayouts[i] = GL_LAYOUT_SHADER_READ_ONLY_EXT;
                waitLayouts[i] = GL_LAYOUT_SHADER_READ_ONLY_EXT;
            }
            glTextures[inputs.length] = output.glTexture;
            signalLayouts[inputs.length] = GL_LAYOUT_GENERAL_EXT;
            waitLayouts[inputs.length] = GL_LAYOUT_TRANSFER_SRC_EXT;

            long bytes = 0;
            for (SharedImage img : images) {
                bytes += img.allocationSize;
            }
            sharedBytes = bytes;

            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                fboA = glGenFramebuffers();
                fboB = glGenFramebuffers();
                staging = glGenBuffers();
                glBindBuffer(GL_COPY_READ_BUFFER, staging);
                glBufferData(GL_COPY_READ_BUFFER, HANDSHAKE_BYTES, GL_STREAM_DRAW);
            }
            srcFbo = fboA;
            dstFbo = fboB;
            handshakeStaging = staging;

            try (MemoryStack stack = stackPush()) {
                if (vk.timestampValidBits() > 0) {
                    LongBuffer pPool = stack.mallocLong(1);
                    VkContext.check(vkCreateQueryPool(vk.device(), VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(2), null, pPool), "vkCreateQueryPool");
                    queryPool = pPool.get(0);
                }
            }

            // Initial layouts, handed to GL; then the feature.
            int family = vk.queueFamily();
            VkCommandBuffer cmd = vk.begin();
            List<Barriers.Transition> init = new ArrayList<>();
            for (SharedImage img : inputs) {
                init.add(Barriers.release(img, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family));
            }
            init.add(Barriers.release(output, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, family));
            Barriers.apply(cmd, init.toArray(new Barriers.Transition[0]));
            vk.submitAndWait(VK_NULL_HANDLE, VK_NULL_HANDLE);

            cmd = vk.begin();
            RrPreset used = requestedPreset;
            String fallback = null;
            try {
                ngx.create(cmd.address(), renderWidth, renderHeight, outputWidth, outputHeight, mode,
                    requestedPreset.ngx, true, false);
            } catch (RuntimeException e) {
                if (requestedPreset == RrPreset.DEFAULT) {
                    throw e;
                }
                fallback = e.getMessage();
                RrLog.warn("NGX did not create DLSS-RR with preset " + requestedPreset.label + " (" + fallback
                    + "); creating it with preset Default instead");
                ngx.drainLog();
                used = RrPreset.DEFAULT;
                cmd = vk.begin();
                ngx.create(cmd.address(), renderWidth, renderHeight, outputWidth, outputHeight, mode, used.ngx, true,
                    false);
            }
            preset = used;
            presetFallback = fallback;
            featureCreated = true;
            vk.submitAndWait(VK_NULL_HANDLE, VK_NULL_HANDLE);
        } catch (RuntimeException e) {
            vk.waitIdle();
            if (featureCreated) {
                try {
                    ngx.release();
                } catch (RuntimeException ignored) {
                }
            }
            if (queryPool != VK_NULL_HANDLE) {
                vkDestroyQueryPool(vk.device(), queryPool, null);
            }
            for (SharedImage img : images) {
                img.close();
            }
            closeQuietly(fboA, fboB, staging);
            throw e;
        }
    }

    private SharedImage add(SharedImage img) {
        images.add(img);
        return img;
    }

    /** Bytes of the shared images. */
    public long sharedBytes() {
        return sharedBytes;
    }

    public RrTiming timing() {
        return timing;
    }

    /** Runs RR on this frame and overwrites the destination texture with its output. */
    public void run(Sources src, Params p, boolean invertJitterX, boolean invertJitterY) {
        boolean bindHitDistance = src.hasHitDistance() && p.worldToView() != null && p.viewToClip() != null;
        boolean bindChangeMask = src.hasChangeMask() && ngx.supportsChangeMask();
        // GL: inputs into the shared images, then hand them to Vulkan.
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, srcFbo);
            glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, src.colorTexture(), 0);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, color.glFramebuffer);
            glBlitFramebuffer(0, 0, renderWidth, renderHeight, 0, 0, renderWidth, renderHeight, GL_COLOR_BUFFER_BIT,
                GL_NEAREST);
            glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);

            glMemoryBarrier(GL_PIXEL_BUFFER_BARRIER_BIT);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            long plane = 4L * renderWidth * renderHeight;
            upload(normals, src.normalBuffer(), 0, GL_RGBA, GL_HALF_FLOAT);
            upload(diffuse, src.albedoBuffer(), 0, GL_RGBA, GL_UNSIGNED_BYTE);
            upload(specular, src.albedoBuffer(), plane, GL_RGBA, GL_UNSIGNED_BYTE);
            upload(motion, src.motionDepthBuffer(), 0, GL_RG, GL_HALF_FLOAT);
            upload(depth, src.motionDepthBuffer(), plane, GL_RED, GL_FLOAT);
            if (bindHitDistance) {
                upload(hitDistance, src.motionDepthBuffer(), 2 * plane, GL_RED, GL_FLOAT);
            }
            if (bindChangeMask) {
                upload(changeMask, src.motionDepthBuffer(), 3 * plane, GL_RED, GL_FLOAT);
            }

            glSignalSemaphoreEXT(glDone.gl, new int[0], glTextures, signalLayouts);
            glFlush();
        }

        // Vulkan: RR between the two semaphores.
        int family = vk.queueFamily();
        VkCommandBuffer cmd = vk.begin();
        if (queryWritten) {
            float ms = readTimestampsMs();
            if (ms >= 0.0f) {
                timing.add(ms);
            }
        }
        List<Barriers.Transition> acquire = new ArrayList<>();
        List<Barriers.Transition> release = new ArrayList<>();
        for (SharedImage img : inputs) {
            acquire.add(Barriers.acquire(img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family));
            release.add(Barriers.release(img, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family));
        }
        acquire.add(Barriers.acquire(output, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, family));
        release.add(Barriers.release(output, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, family));
        Barriers.apply(cmd, acquire.toArray(new Barriers.Transition[0]));

        Ngx.Inputs in = new Ngx.Inputs();
        in.color = color;
        in.diffuseAlbedo = diffuse;
        in.specularAlbedo = specular;
        in.normals = normals;
        in.depth = depth;
        in.motion = motion;
        in.output = output;
        in.renderWidth = renderWidth;
        in.renderHeight = renderHeight;
        in.jitterX = invertJitterX ? -p.jitterX() : p.jitterX();
        in.jitterY = invertJitterY ? -p.jitterY() : p.jitterY();
        in.reset = p.reset();
        in.frameTimeMs = p.frameTimeMs();
        if (bindHitDistance) {
            in.specularHitDistance = hitDistance;
            in.worldToView = p.worldToView();
            in.viewToClip = p.viewToClip();
        }
        if (bindChangeMask) {
            in.biasCurrentColorMask = changeMask;
        }
        if (queryPool != VK_NULL_HANDLE) {
            vkCmdResetQueryPool(cmd, queryPool, 0, 2);
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, 0);
        }
        ngx.evaluate(cmd.address(), in);
        if (queryPool != VK_NULL_HANDLE) {
            vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, 1);
            queryWritten = true;
        }
        Barriers.apply(cmd, release.toArray(new Barriers.Transition[0]));
        vk.submitAsync(glDone.vk, vkDone.vk);

        // GL: wait for RR, copy its output over the destination and tell the pack.
        try (GlInterop.SavedState saved = new GlInterop.SavedState();
             MemoryStack stack = stackPush()) {
            glWaitSemaphoreEXT(vkDone.gl, new int[0], glTextures, waitLayouts);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, output.glFramebuffer);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, dstFbo);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, src.outputTexture(), 0);
            glDrawBuffer(GL_COLOR_ATTACHMENT0);
            glBlitFramebuffer(0, 0, outputWidth, outputHeight, 0, 0, outputWidth, outputHeight, GL_COLOR_BUFFER_BIT,
                GL_NEAREST);
            glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, 0, 0);

            IntBuffer word = stack.ints(HANDSHAKE_MAGIC, p.frameCounter(), renderWidth, renderHeight);
            glBindBuffer(GL_COPY_READ_BUFFER, handshakeStaging);
            glBufferSubData(GL_COPY_READ_BUFFER, 0, word);
            glBindBuffer(GL_COPY_WRITE_BUFFER, src.handshakeBuffer());
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, 0, HANDSHAKE_BYTES);
        }
    }

    private void upload(SharedImage img, int buffer, long offset, int format, int type) {
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
        glBindTexture(GL_TEXTURE_2D, img.glTexture);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, renderWidth, renderHeight, format, type, offset);
    }

    private float readTimestampsMs() {
        try (MemoryStack stack = stackPush()) {
            LongBuffer ts = stack.mallocLong(2);
            int r = vkGetQueryPoolResults(vk.device(), queryPool, 0, 2, ts, 8, VK_QUERY_RESULT_64_BIT);
            if (r != VK_SUCCESS) {
                return -1.0f;
            }
            long mask = vk.timestampValidBits() >= 64 ? -1L : (1L << vk.timestampValidBits()) - 1;
            long delta = (ts.get(1) - ts.get(0)) & mask;
            return (float) (delta * vk.timestampPeriodNs() / 1.0e6);
        }
    }

    private static void closeQuietly(int fboA, int fboB, int staging) {
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            if (fboA != 0) glDeleteFramebuffers(fboA);
            if (fboB != 0) glDeleteFramebuffers(fboB);
            if (staging != 0) glDeleteBuffers(staging);
        } catch (RuntimeException ignored) {
        }
    }

    /** Waits for the last submit, then frees the feature, the images and the GL helpers. */
    @Override
    public void close() {
        vk.waitIdle();
        if (featureCreated) {
            try {
                ngx.release();
            } catch (RuntimeException ignored) {
            }
            featureCreated = false;
        }
        if (queryPool != VK_NULL_HANDLE) {
            vkDestroyQueryPool(vk.device(), queryPool, null);
            queryPool = VK_NULL_HANDLE;
        }
        for (SharedImage img : images) {
            img.close();
        }
        images.clear();
        closeQuietly(srcFbo, dstFbo, handshakeStaging);
    }
}
