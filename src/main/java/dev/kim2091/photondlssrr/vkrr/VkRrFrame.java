package dev.kim2091.photondlssrr.vkrr;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrTiming;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * DLSS-RR on one real frame, recorded into a command buffer of the device that renders the frame. The
 * colour sub-rectangle is blit from the pack's colour image and the guides are copied from the pack's
 * storage buffers into RR's own images; NGX evaluates; its output is blit over the colour image and the
 * handshake is written with vkCmdUpdateBuffer. Nothing leaves the device and nothing waits on the CPU.
 *
 * The colour image is expected in VK_IMAGE_LAYOUT_GENERAL, before and after. RR's inputs rest in
 * SHADER_READ_ONLY_OPTIMAL between frames, its output in TRANSFER_SRC_OPTIMAL. Everything the caller
 * recorded before is made visible with one global barrier at the start, and everything this records is
 * made visible to what follows with one at the end.
 */
public final class VkRrFrame implements AutoCloseable {
    private static final int TIMESTAMP_SLOTS = 4;

    /**
     * The pack's objects of one frame: the colour image (size and format), and the planar guide buffers
     * with a row length equal to the render width. With hasHitDistance the motion/depth buffer holds a
     * third plane, the specular hit distance; with hasChangeMask a fourth, the changed-surface mask RR
     * takes as its bias-current-colour mask.
     */
    public record Sources(long colorImage, int colorFormat, int colorWidth, int colorHeight, long normalBuffer,
                          long albedoBuffer, long motionDepthBuffer, long handshakeBuffer, boolean hasHitDistance,
                          boolean hasChangeMask) {
        public Sources(long colorImage, int colorFormat, int colorWidth, int colorHeight, long normalBuffer,
                       long albedoBuffer, long motionDepthBuffer, long handshakeBuffer, boolean hasHitDistance) {
            this(colorImage, colorFormat, colorWidth, colorHeight, normalBuffer, albedoBuffer, motionDepthBuffer,
                handshakeBuffer, hasHitDistance, false);
        }
    }

    private final VkRrDevice dev;
    private final Ngx ngx;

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

    private final List<DeviceImage> images = new ArrayList<>();
    private final DeviceImage color;
    private final DeviceImage normals;
    private final DeviceImage diffuse;
    private final DeviceImage specular;
    private final DeviceImage motion;
    private final DeviceImage depth;
    private final DeviceImage hitDistance;
    private final DeviceImage changeMask;
    private final DeviceImage output;
    private final DeviceImage[] inputs;
    private final long bytes;

    private long queryPool = VK_NULL_HANDLE;
    private final boolean[] queryWritten = new boolean[TIMESTAMP_SLOTS];
    private int frameIndex;
    private boolean featureCreated;
    private final RrTiming timing = new RrTiming(240);

    public VkRrFrame(VkRrDevice dev, Ngx ngx, int renderWidth, int renderHeight, int outputWidth, int outputHeight,
                     int mode, RrPreset requestedPreset) {
        this.dev = dev;
        this.ngx = ngx;
        this.renderWidth = renderWidth;
        this.renderHeight = renderHeight;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.mode = mode;
        this.requestedPreset = requestedPreset;
        RrPreset used = requestedPreset;
        String fallback = null;
        try {
            color = add(new DeviceImage(dev, "rr-color", DeviceImage.RGBA16F, renderWidth, renderHeight));
            normals = add(new DeviceImage(dev, "rr-normals", DeviceImage.RGBA16F, renderWidth, renderHeight));
            diffuse = add(new DeviceImage(dev, "rr-diffuse", DeviceImage.RGBA8, renderWidth, renderHeight));
            specular = add(new DeviceImage(dev, "rr-specular", DeviceImage.RGBA8, renderWidth, renderHeight));
            motion = add(new DeviceImage(dev, "rr-motion", DeviceImage.RG16F, renderWidth, renderHeight));
            depth = add(new DeviceImage(dev, "rr-depth", DeviceImage.R32F, renderWidth, renderHeight));
            hitDistance = add(new DeviceImage(dev, "rr-hitdist", DeviceImage.R32F, renderWidth, renderHeight));
            changeMask = add(new DeviceImage(dev, "rr-changemask", DeviceImage.R32F, renderWidth, renderHeight));
            output = add(new DeviceImage(dev, "rr-output", DeviceImage.RGBA16F, outputWidth, outputHeight));
            inputs = new DeviceImage[] {color, normals, diffuse, specular, motion, depth, hitDistance, changeMask};
            long total = 0;
            for (DeviceImage img : images) {
                total += img.allocationSize;
            }
            bytes = total;

            if (dev.timestampValidBits() > 0) {
                try (MemoryStack stack = stackPush()) {
                    LongBuffer pPool = stack.mallocLong(1);
                    VkRrDevice.check(vkCreateQueryPool(dev.device(), VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(2 * TIMESTAMP_SLOTS), null, pPool),
                        "vkCreateQueryPool");
                    queryPool = pPool.get(0);
                }
            }

            dev.submitOnce(cmd -> {
                try (MemoryStack stack = stackPush()) {
                    VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(images.size(), stack);
                    for (int i = 0; i < inputs.length; i++) {
                        transition(b.get(i), inputs[i], VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, 0, VK_ACCESS_SHADER_READ_BIT);
                    }
                    transition(b.get(inputs.length), output, VK_IMAGE_LAYOUT_UNDEFINED,
                        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, 0, VK_ACCESS_TRANSFER_READ_BIT);
                    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                        null, null, b);
                }
            });
            try {
                dev.submitOnce(cmd -> ngx.create(cmd.address(), renderWidth, renderHeight, outputWidth, outputHeight,
                    mode, requestedPreset.ngx, true, false));
            } catch (RuntimeException e) {
                if (requestedPreset == RrPreset.DEFAULT) {
                    throw e;
                }
                fallback = e.getMessage();
                RrLog.warn("NGX did not create DLSS-RR with preset " + requestedPreset.label + " (" + fallback
                    + "); creating it with preset Default instead (Vulkan backend)");
                ngx.drainLog();
                used = RrPreset.DEFAULT;
                dev.submitOnce(cmd -> ngx.create(cmd.address(), renderWidth, renderHeight, outputWidth, outputHeight,
                    mode, RrPreset.DEFAULT.ngx, true, false));
            }
            featureCreated = true;
        } catch (RuntimeException e) {
            close();
            throw e;
        }
        preset = used;
        presetFallback = fallback;
    }

    private DeviceImage add(DeviceImage img) {
        images.add(img);
        return img;
    }

    /** Bytes of RR's own images. */
    public long imageBytes() {
        return bytes;
    }

    public RrTiming timing() {
        return timing;
    }

    /** Records RR on this frame into cmd, which must be outside a render pass. */
    public void record(VkCommandBuffer cmd, Sources src, RrFrame.Params p, boolean invertJitterX,
                       boolean invertJitterY) {
        boolean bindHitDistance = src.hasHitDistance() && p.worldToView() != null && p.viewToClip() != null;
        boolean bindChangeMask = src.hasChangeMask() && ngx.supportsChangeMask();
        int slot = frameIndex++ % TIMESTAMP_SLOTS;
        readTimestamp(slot);
        try (MemoryStack stack = stackPush()) {
            // What the pack wrote, then RR's images from their resting layouts into copy destinations.
            VkMemoryBarrier.Buffer before = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
            VkImageMemoryBarrier.Buffer toCopy = VkImageMemoryBarrier.calloc(inputs.length + 1, stack);
            for (int i = 0; i < inputs.length; i++) {
                transition(toCopy.get(i), inputs[i], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
            }
            transition(toCopy.get(inputs.length), output, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, before, null, toCopy);

            VkImageBlit.Buffer in = VkImageBlit.calloc(1, stack);
            in.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            in.srcOffsets(1).set(renderWidth, renderHeight, 1);
            in.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            in.dstOffsets(1).set(renderWidth, renderHeight, 1);
            vkCmdBlitImage(cmd, src.colorImage(), VK_IMAGE_LAYOUT_GENERAL, color.image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, in, VK_FILTER_NEAREST);

            long plane = 4L * renderWidth * renderHeight;
            copy(cmd, stack, src.normalBuffer(), 0, normals);
            copy(cmd, stack, src.albedoBuffer(), 0, diffuse);
            copy(cmd, stack, src.albedoBuffer(), plane, specular);
            copy(cmd, stack, src.motionDepthBuffer(), 0, motion);
            copy(cmd, stack, src.motionDepthBuffer(), plane, depth);
            if (bindHitDistance) {
                copy(cmd, stack, src.motionDepthBuffer(), 2 * plane, hitDistance);
            }
            if (bindChangeMask) {
                copy(cmd, stack, src.motionDepthBuffer(), 3 * plane, changeMask);
            }

            VkImageMemoryBarrier.Buffer toRead = VkImageMemoryBarrier.calloc(inputs.length, stack);
            for (int i = 0; i < inputs.length; i++) {
                transition(toRead.get(i), inputs[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            }
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null,
                null, toRead);

            Ngx.Inputs rr = new Ngx.Inputs();
            rr.color = color;
            rr.diffuseAlbedo = diffuse;
            rr.specularAlbedo = specular;
            rr.normals = normals;
            rr.depth = depth;
            rr.motion = motion;
            rr.output = output;
            rr.renderWidth = renderWidth;
            rr.renderHeight = renderHeight;
            rr.jitterX = invertJitterX ? -p.jitterX() : p.jitterX();
            rr.jitterY = invertJitterY ? -p.jitterY() : p.jitterY();
            rr.reset = p.reset();
            rr.frameTimeMs = p.frameTimeMs();
            if (bindHitDistance) {
                rr.specularHitDistance = hitDistance;
                rr.worldToView = p.worldToView();
                rr.viewToClip = p.viewToClip();
            }
            if (bindChangeMask) {
                rr.biasCurrentColorMask = changeMask;
            }
            if (queryPool != VK_NULL_HANDLE) {
                vkCmdResetQueryPool(cmd, queryPool, 2 * slot, 2);
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, 2 * slot);
            }
            ngx.evaluate(cmd.address(), rr);
            if (queryPool != VK_NULL_HANDLE) {
                vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, 2 * slot + 1);
                queryWritten[slot] = true;
            }

            // RR's output into a copy source; the colour image's reads by the first blit come first.
            VkImageMemoryBarrier.Buffer toBlit = VkImageMemoryBarrier.calloc(1, stack);
            transition(toBlit.get(0), output, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT);
            VkMemoryBarrier.Buffer war = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, war, null, toBlit);

            VkImageBlit.Buffer out = VkImageBlit.calloc(1, stack);
            out.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            out.srcOffsets(1).set(outputWidth, outputHeight, 1);
            out.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            out.dstOffsets(1).set(outputWidth, outputHeight, 1);
            vkCmdBlitImage(cmd, output.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, src.colorImage(),
                VK_IMAGE_LAYOUT_GENERAL, out, VK_FILTER_NEAREST);

            vkCmdUpdateBuffer(cmd, src.handshakeBuffer(), 0, stack.ints(RrFrame.HANDSHAKE_MAGIC, p.frameCounter(),
                renderWidth, renderHeight));

            VkMemoryBarrier.Buffer after = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, after,
                null, null);
        }
    }

    private void copy(VkCommandBuffer cmd, MemoryStack stack, long buffer, long offset, DeviceImage img) {
        VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
            .bufferOffset(offset)
            .bufferRowLength(renderWidth)
            .bufferImageHeight(renderHeight);
        region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        region.imageExtent().set(renderWidth, renderHeight, 1);
        vkCmdCopyBufferToImage(cmd, buffer, img.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
    }

    private static void transition(VkImageMemoryBarrier b, DeviceImage img, int oldLayout, int newLayout, int srcAccess,
                                   int dstAccess) {
        b.sType$Default()
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(img.image);
        b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    }

    /** Reads the slot's timestamps from TIMESTAMP_SLOTS frames ago, when the GPU has written them. */
    private void readTimestamp(int slot) {
        if (queryPool == VK_NULL_HANDLE || !queryWritten[slot]) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            LongBuffer ts = stack.mallocLong(2);
            int r = vkGetQueryPoolResults(dev.device(), queryPool, 2 * slot, 2, ts, 8, VK_QUERY_RESULT_64_BIT);
            if (r != VK_SUCCESS) {
                return;
            }
            long mask = dev.timestampValidBits() >= 64 ? -1L : (1L << dev.timestampValidBits()) - 1;
            long delta = (ts.get(1) - ts.get(0)) & mask;
            timing.add((float) (delta * dev.timestampPeriodNs() / 1.0e6));
        }
    }

    /**
     * Waits for the queue, then frees the feature and the images. Only call it between frames, before
     * anything of the current frame that uses them is recorded.
     */
    @Override
    public void close() {
        dev.waitQueueIdle();
        if (featureCreated) {
            try {
                ngx.release();
            } catch (RuntimeException ignored) {
            }
            featureCreated = false;
        }
        if (queryPool != VK_NULL_HANDLE) {
            vkDestroyQueryPool(dev.device(), queryPool, null);
            queryPool = VK_NULL_HANDLE;
        }
        for (DeviceImage img : images) {
            img.close();
        }
        images.clear();
    }
}
