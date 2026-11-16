package dev.kim2091.photondlssrr.rr;

import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.vk.Barriers;
import dev.kim2091.photondlssrr.vk.HostBuffer;
import dev.kim2091.photondlssrr.vk.SharedImage;
import dev.kim2091.photondlssrr.vk.SharedSemaphore;
import dev.kim2091.photondlssrr.vk.VkContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

/**
 * DLSS-RR on a synthetic frame: a constant-albedo scene in four lighting bands with strong per-pixel
 * white noise, flat normals, depth 10, zero motion and roughness 1, fed for a number of frames with a
 * Halton jitter sequence. Passes when the output is much less noisy than the input.
 */
public final class RrTestFrame {
    public static final int WIDTH = 640;
    public static final int HEIGHT = 360;
    public static final int FRAMES = 32;
    static final float ALBEDO = 0.5f;
    static final float SPECULAR_ALBEDO = 0.04f;
    static final float DEPTH = 10.0f;
    static final float[] BANDS = {0.25f, 0.5f, 1.0f, 2.0f};
    static final float PASS_RATIO = 0.5f;
    // Rows measured for noise: image rows 16..199. NGX's on-screen indicator text sits in the last rows.
    static final int STATS_Y0 = 16;
    static final int STATS_Y1 = 200;

    public record Result(boolean pass, String summary, List<SharedImage> images, float gpuMs, long vramBytes) {
    }

    private RrTestFrame() {
    }

    public static Result run(VkContext vk, Ngx ngx, SharedSemaphore vkDone) {
        List<SharedImage> all = new ArrayList<>();
        HostBuffer upload = null;
        HostBuffer readOut = null;
        HostBuffer readIn = null;
        long queryPool = VK_NULL_HANDLE;
        boolean featureCreated = false;
        try {
            SharedImage color = add(all, new SharedImage(vk, "rr-color", SharedImage.Format.RGBA16F, WIDTH, HEIGHT));
            SharedImage diffuse = add(all, new SharedImage(vk, "rr-diffuse", SharedImage.Format.RGBA8, WIDTH, HEIGHT));
            SharedImage specular = add(all, new SharedImage(vk, "rr-specular", SharedImage.Format.RGBA8, WIDTH, HEIGHT));
            SharedImage normals = add(all, new SharedImage(vk, "rr-normals", SharedImage.Format.RGBA16F, WIDTH, HEIGHT));
            SharedImage depth = add(all, new SharedImage(vk, "rr-depth", SharedImage.Format.R32F, WIDTH, HEIGHT));
            SharedImage motion = add(all, new SharedImage(vk, "rr-motion", SharedImage.Format.RG16F, WIDTH, HEIGHT));
            SharedImage output = add(all, new SharedImage(vk, "rr-output", SharedImage.Format.RGBA16F, WIDTH, HEIGHT));

            long bytes = (long) WIDTH * HEIGHT * 8;
            upload = new HostBuffer(vk, bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
            readOut = new HostBuffer(vk, bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            readIn = new HostBuffer(vk, bytes, VK_BUFFER_USAGE_TRANSFER_DST_BIT);

            boolean timestamps = vk.timestampValidBits() > 0;
            if (timestamps) {
                try (MemoryStack stack = stackPush()) {
                    LongBuffer pPool = stack.mallocLong(1);
                    VkContext.check(vkCreateQueryPool(vk.device(), VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(2), null, pPool), "vkCreateQueryPool");
                    queryPool = pPool.get(0);
                }
            }

            int[] optimal = ngx.optimal(Ngx.MODE_DLAA, WIDTH, HEIGHT);
            RrLog.info(String.format(Locale.ROOT, "RR test frame: NGX optimal render size for DLAA at %dx%d is %dx%d",
                WIDTH, HEIGHT, optimal[0], optimal[1]));

            VkCommandBuffer cmd = vk.begin();
            ngx.create(cmd.address(), WIDTH, HEIGHT, WIDTH, HEIGHT, Ngx.MODE_DLAA, Ngx.PRESET_DEFAULT, true, false);
            featureCreated = true;
            vk.submitAndWait(VK_NULL_HANDLE, VK_NULL_HANDLE);
            long vram = ngx.vramBytes();

            SplittableRandom random = new SplittableRandom(20261109L);
            Ngx.Inputs in = new Ngx.Inputs();
            in.color = color;
            in.diffuseAlbedo = diffuse;
            in.specularAlbedo = specular;
            in.normals = normals;
            in.depth = depth;
            in.motion = motion;
            in.output = output;
            in.renderWidth = WIDTH;
            in.renderHeight = HEIGHT;
            in.frameTimeMs = 16.6f;

            int family = vk.queueFamily();
            float gpuMs = -1.0f;
            for (int frame = 0; frame < FRAMES; frame++) {
                fillNoisyColor(upload.mapped.order(ByteOrder.nativeOrder()), random);
                boolean last = frame == FRAMES - 1;
                cmd = vk.begin();
                if (frame == 0) {
                    Barriers.apply(cmd,
                        Barriers.of(diffuse, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
                        Barriers.of(specular, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
                        Barriers.of(normals, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
                        Barriers.of(depth, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
                        Barriers.of(motion, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
                        Barriers.of(output, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL));
                    clear(cmd, diffuse, ALBEDO, ALBEDO, ALBEDO, 1.0f);
                    clear(cmd, specular, SPECULAR_ALBEDO, SPECULAR_ALBEDO, SPECULAR_ALBEDO, 1.0f);
                    clear(cmd, normals, 0.0f, 0.0f, 1.0f, 1.0f);
                    clear(cmd, depth, DEPTH, 0.0f, 0.0f, 0.0f);
                    clear(cmd, motion, 0.0f, 0.0f, 0.0f, 0.0f);
                    Barriers.apply(cmd,
                        Barriers.of(diffuse, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
                        Barriers.of(specular, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
                        Barriers.of(normals, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
                        Barriers.of(depth, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
                        Barriers.of(motion, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL));
                }
                Barriers.apply(cmd, Barriers.of(color,
                    frame == 0 ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL));
                copyBufferToImage(cmd, upload, color);
                Barriers.apply(cmd, Barriers.of(color, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL));

                in.jitterX = halton(frame + 1, 2) - 0.5f;
                in.jitterY = halton(frame + 1, 3) - 0.5f;
                in.reset = frame == 0;
                if (queryPool != VK_NULL_HANDLE) {
                    vkCmdResetQueryPool(cmd, queryPool, 0, 2);
                    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, 0);
                }
                ngx.evaluate(cmd.address(), in);
                if (queryPool != VK_NULL_HANDLE) {
                    vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, 1);
                }

                if (last) {
                    Barriers.apply(cmd,
                        Barriers.of(output, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
                        Barriers.of(color, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL));
                    copyImageToBuffer(cmd, output, readOut);
                    copyImageToBuffer(cmd, color, readIn);
                    Barriers.apply(cmd,
                        Barriers.release(output, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family),
                        Barriers.release(color, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, family));
                }
                vk.submitAndWait(VK_NULL_HANDLE, last ? vkDone.vk : VK_NULL_HANDLE);
                if (queryPool != VK_NULL_HANDLE) {
                    gpuMs = readTimestampsMs(vk, queryPool);
                }
            }

            int glError;
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                glWaitSemaphoreEXT(vkDone.gl, new int[0], new int[] {color.glTexture, output.glTexture},
                    new int[] {GL_LAYOUT_SHADER_READ_ONLY_EXT, GL_LAYOUT_SHADER_READ_ONLY_EXT});
                glError = GlInterop.drainErrors();
            }

            ngx.release();
            featureCreated = false;

            StringBuilder bands = new StringBuilder();
            boolean ratiosOk = true;
            boolean finite = true;
            int bandWidth = WIDTH / BANDS.length;
            for (int band = 0; band < BANDS.length; band++) {
                int x0 = band * bandWidth + 16;
                int x1 = (band + 1) * bandWidth - 16;
                double[] sIn = stats(readIn.mapped.order(ByteOrder.nativeOrder()), x0, x1, STATS_Y0, STATS_Y1);
                double[] sOut = stats(readOut.mapped.order(ByteOrder.nativeOrder()), x0, x1, STATS_Y0, STATS_Y1);
                double ratio = sOut[1] / Math.max(1e-9, sIn[1]);
                finite &= Double.isFinite(sOut[0]) && Double.isFinite(sOut[1]);
                ratiosOk &= ratio < PASS_RATIO;
                bands.append(String.format(Locale.ROOT, " [band %d light %.2f: in mean %.3f sd %.3f, out mean %.3f sd %.3f, sd ratio %.3f]",
                    band, BANDS[band], sIn[0], sIn[1], sOut[0], sOut[1], ratio));
            }
            if (dumpDir != null) {
                writePpm(dumpDir.resolve("rr-test-input.ppm"), readIn.mapped.order(ByteOrder.nativeOrder()));
                writePpm(dumpDir.resolve("rr-test-output.ppm"), readOut.mapped.order(ByteOrder.nativeOrder()));
            }
            boolean pass = ratiosOk && finite && glError == GL_NO_ERROR && vk.validationErrors() == 0;
            String summary = String.format(Locale.ROOT,
                "%s: %d frames DLAA %dx%d, requested preset Default; RR GPU time %s; NGX VRAM %s; GL error %s; Vulkan validation errors %d%s (NGX-internal %d);%s",
                pass ? "PASS" : "FAIL", FRAMES, WIDTH, HEIGHT,
                gpuMs < 0 ? "n/a" : String.format(Locale.ROOT, "%.3f ms (last frame)", gpuMs),
                vram > 0 ? String.format(Locale.ROOT, "%.1f MB", vram / 1048576.0) : "n/a",
                GlInterop.errorName(glError), vk.validationErrors(), vk.validationEnabled() ? "" : " (validation off)",
                vk.ngxInternalValidationErrors(), bands);
            return new Result(pass, summary, List.of(color, output), gpuMs, vram);
        } catch (RuntimeException e) {
            vk.waitIdle();
            if (featureCreated) {
                try {
                    ngx.release();
                } catch (RuntimeException ignored) {
                }
            }
            for (SharedImage img : all) {
                img.close();
            }
            all.clear();
            throw e;
        } finally {
            vk.waitIdle();
            if (upload != null) upload.close();
            if (readOut != null) readOut.close();
            if (readIn != null) readIn.close();
            if (queryPool != VK_NULL_HANDLE) vkDestroyQueryPool(vk.device(), queryPool, null);
            for (SharedImage img : all) {
                if (!img.name.equals("rr-color") && !img.name.equals("rr-output")) {
                    img.close();
                }
            }
        }
    }

    /** When set, the last input and output frames are written there as tonemapped PPM images. */
    public static volatile java.nio.file.Path dumpDir;

    private static void writePpm(java.nio.file.Path path, ByteBuffer rgba16f) {
        byte[] header = ("P6\n" + WIDTH + " " + HEIGHT + "\n255\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] out = new byte[header.length + WIDTH * HEIGHT * 3];
        System.arraycopy(header, 0, out, 0, header.length);
        int o = header.length;
        for (int i = 0; i < WIDTH * HEIGHT; i++) {
            for (int c = 0; c < 3; c++) {
                float v = Float.float16ToFloat(rgba16f.getShort(i * 8 + c * 2));
                float t = Math.max(0.0f, v) / (1.0f + Math.max(0.0f, v));
                out[o++] = (byte) Math.round(255.0f * (float) Math.pow(t, 1.0 / 2.2));
            }
        }
        try {
            java.nio.file.Files.createDirectories(path.getParent());
            java.nio.file.Files.write(path, out);
            RrLog.info("Wrote " + path);
        } catch (java.io.IOException e) {
            RrLog.warn("Could not write " + path + ": " + e);
        }
    }

    private static SharedImage add(List<SharedImage> list, SharedImage img) {
        list.add(img);
        return img;
    }

    private static void clear(VkCommandBuffer cmd, SharedImage img, float r, float g, float b, float a) {
        try (MemoryStack stack = stackPush()) {
            VkClearColorValue c = VkClearColorValue.calloc(stack);
            c.float32(0, r).float32(1, g).float32(2, b).float32(3, a);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            vkCmdClearColorImage(cmd, img.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, c, range);
        }
    }

    private static void copyBufferToImage(VkCommandBuffer cmd, HostBuffer buf, SharedImage img) {
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.get(0).imageExtent().set(img.width, img.height, 1);
            vkCmdCopyBufferToImage(cmd, buf.buffer, img.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        }
    }

    private static void copyImageToBuffer(VkCommandBuffer cmd, SharedImage img, HostBuffer buf) {
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.get(0).imageExtent().set(img.width, img.height, 1);
            vkCmdCopyImageToBuffer(cmd, img.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buf.buffer, region);
        }
    }

    /** Lighting band times albedo times uniform noise in [0, 2), grey, as RGBA16F. */
    static void fillNoisyColor(ByteBuffer dst, SplittableRandom random) {
        int bandWidth = WIDTH / BANDS.length;
        int p = 0;
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                float light = BANDS[Math.min(BANDS.length - 1, x / bandWidth)];
                float v = ALBEDO * light * (float) (random.nextDouble() * 2.0);
                short h = Float.floatToFloat16(v);
                dst.putShort(p, h);
                dst.putShort(p + 2, h);
                dst.putShort(p + 4, h);
                dst.putShort(p + 6, Float.floatToFloat16(1.0f));
                p += 8;
            }
        }
    }

    /** Mean and standard deviation of the red channel of an RGBA16F image over a rect. */
    static double[] stats(ByteBuffer src, int x0, int x1, int y0, int y1) {
        double sum = 0;
        double sumSq = 0;
        long n = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                double v = Float.float16ToFloat(src.getShort((y * WIDTH + x) * 8));
                sum += v;
                sumSq += v * v;
                n++;
            }
        }
        double mean = sum / n;
        return new double[] {mean, Math.sqrt(Math.max(0, sumSq / n - mean * mean))};
    }

    static float halton(int index, int base) {
        float f = 1.0f;
        float r = 0.0f;
        int i = index;
        while (i > 0) {
            f /= base;
            r += f * (i % base);
            i /= base;
        }
        return r;
    }

    private static float readTimestampsMs(VkContext vk, long pool) {
        try (MemoryStack stack = stackPush()) {
            LongBuffer ts = stack.mallocLong(2);
            int r = vkGetQueryPoolResults(vk.device(), pool, 0, 2, ts, 8, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WAIT_BIT);
            if (r != VK_SUCCESS) {
                return -1.0f;
            }
            long mask = vk.timestampValidBits() >= 64 ? -1L : (1L << vk.timestampValidBits()) - 1;
            long delta = (ts.get(1) - ts.get(0)) & mask;
            return (float) (delta * vk.timestampPeriodNs() / 1.0e6);
        }
    }
}
