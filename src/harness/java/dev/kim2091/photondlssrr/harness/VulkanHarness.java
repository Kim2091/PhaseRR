package dev.kim2091.photondlssrr.harness;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.vk.VkContext;
import dev.kim2091.photondlssrr.vkrr.DeviceImage;
import dev.kim2091.photondlssrr.vkrr.VkFrameRequest;
import dev.kim2091.photondlssrr.vkrr.VkNgxBoot;
import dev.kim2091.photondlssrr.vkrr.VkRrDevice;
import dev.kim2091.photondlssrr.vkrr.VkRrFrame;
import dev.kim2091.photondlssrr.vkrr.VkRrRuntime;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * The Vulkan backend path outside the game: a Vulkan instance and device made the way Minecraft 26.3's
 * Vulkan backend makes them (its required extensions and features), with the extensions the mod's mixins
 * add for NGX, then {@link VkRrRuntime#runFrame} recorded into an ordinary command buffer, on objects
 * shaped like Iris 1.12's: a window-sized R11G11B10F colortex0 in VK_IMAGE_LAYOUT_GENERAL and storage
 * buffers in the pack's planar guide layout. Runs DLAA, then Performance (a render scale change, so the
 * feature is recreated), checks the handshake, the output and the validation layer, and reports RR GPU
 * time. Not part of the mod jar.
 *
 * Arguments: dllDir shimDir logDir [validation true|false]
 */
public final class VulkanHarness {
    /** Device extensions Minecraft 26.3 requires (VulkanFeatureSets.REQUIRED_FEATURESET), read with javap. */
    private static final List<String> MINECRAFT_REQUIRED = List.of("VK_KHR_swapchain", "VK_KHR_dynamic_rendering",
        "VK_KHR_push_descriptor", "VK_KHR_synchronization2", "VK_EXT_vertex_attribute_divisor");
    /** Device extensions Minecraft enables when the GPU has them. */
    private static final List<String> MINECRAFT_OPTIONAL = List.of("VK_EXT_multi_draw", "VK_EXT_calibrated_timestamps",
        "VK_NV_device_diagnostic_checkpoints");
    private static final int MOTION_DEPTH_PLANES = 5;

    private VulkanHarness() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 3) {
            System.err.println("usage: VulkanHarness <dir with the NVIDIA RR library> <dir with the shim> <log dir> [validation]");
            System.exit(2);
        }
        Path dllDir = Path.of(args[0]);
        Path shimDir = Path.of(args[1]);
        Path logDir = Path.of(args[2]);
        boolean validation = args.length > 3 && Boolean.parseBoolean(args[3]);
        Files.createDirectories(logDir);
        RrRuntime.get().configure(RrSettings.forTests(dllDir, shimDir, logDir, validation), 20);

        boolean pass;
        try (Harness h = new Harness(validation)) {
            List<String> results = new ArrayList<>();
            boolean dlaa = h.run("DLAA", 1920, 1080, 1.0f, 60, results);
            boolean perf = h.run("Performance", 2560, 1440, 0.5f, 90, results);
            boolean back = h.run("DLAA again", 1920, 1080, 1.0f, 30, results);
            VkRrRuntime.get().teardown();
            int validationErrors = h.vk.validationErrors();
            int ngxInternal = h.vk.ngxInternalValidationErrors();
            System.out.println();
            System.out.println("==== Status ====");
            for (String line : RrStatus.lines()) {
                System.out.println(line);
            }
            System.out.println();
            for (String r : results) {
                System.out.println(r);
            }
            System.out.println("Validation: " + (h.vk.validationEnabled() ? validationErrors + " error(s) on the mod's "
                + "objects, " + ngxInternal + " on NGX-internal objects" : "off"));
            pass = dlaa && perf && back && validationErrors == 0;
            System.out.println("==== Result: Vulkan backend DLAA " + (dlaa ? "PASS" : "FAIL") + ", Performance "
                + (perf ? "PASS" : "FAIL") + ", DLAA after resize " + (back ? "PASS" : "FAIL") + ", validation "
                + (validationErrors == 0 ? "PASS" : "FAIL") + " ====");
        }
        System.exit(pass ? 0 : 1);
    }

    private static final class Harness implements AutoCloseable {
        final VkContext vk;
        final VkDevice device;
        final VkQueue queue;
        final int family;
        final VkRrDevice rrDevice;
        final long pool;
        final long fence;

        Harness(boolean validation) {
            List<String> missing = new ArrayList<>();
            // Surface extensions as a game would enable them; only those the loader offers (a Wayland-only
            // setup has no xlib), since nothing here presents.
            Set<String> available = instanceExtensionNames();
            Set<String> wanted = new LinkedHashSet<>();
            for (String ext : List.of("VK_KHR_surface", "VK_KHR_win32_surface", "VK_KHR_xlib_surface",
                "VK_KHR_xcb_surface", "VK_KHR_wayland_surface")) {
                if (available.contains(ext)) {
                    wanted.add(ext);
                }
            }
            wanted.addAll(VkNgxBoot.instanceExtensions(available));
            vk = VkContext.createInstance(new ArrayList<>(wanted), validation, missing);
            VkContext.PhysicalDeviceInfo nvidia = null;
            for (VkContext.PhysicalDeviceInfo pd : vk.physicalDevices()) {
                if (pd.vendorId() == 0x10DE) {
                    nvidia = pd;
                    break;
                }
            }
            if (nvidia == null) {
                throw new IllegalStateException("no NVIDIA Vulkan device");
            }
            VkPhysicalDevice pd = nvidia.handle();
            try (MemoryStack stack = stackPush()) {
                IntBuffer count = stack.mallocInt(1);
                vkGetPhysicalDeviceQueueFamilyProperties(pd, count, null);
                VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(count.get(0), stack);
                vkGetPhysicalDeviceQueueFamilyProperties(pd, count, families);
                int f = -1;
                for (int i = 0; i < families.capacity(); i++) {
                    if ((families.get(i).queueFlags() & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT))
                        == (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) {
                        f = i;
                        break;
                    }
                }
                family = f;

                Set<String> deviceAvailable = deviceExtensionNames(pd);
                Set<String> enable = new LinkedHashSet<>();
                for (String ext : MINECRAFT_REQUIRED) {
                    if (!deviceAvailable.contains(ext)) {
                        throw new IllegalStateException("Minecraft needs " + ext);
                    }
                    enable.add(ext);
                }
                for (String ext : MINECRAFT_OPTIONAL) {
                    if (deviceAvailable.contains(ext)) {
                        enable.add(ext);
                    }
                }
                List<String> ngx = VkNgxBoot.deviceExtensions(vk.instance().address(), pd.address(), deviceAvailable);
                enable.addAll(ngx);
                System.out.println("Device extensions (Minecraft + NGX): " + String.join(", ", enable));

                VkPhysicalDeviceVulkan12Features s12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
                VK11.vkGetPhysicalDeviceFeatures2(pd, VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(s12));
                VkPhysicalDeviceVulkan13Features f13 = VkPhysicalDeviceVulkan13Features.calloc(stack).sType$Default()
                    .synchronization2(true).dynamicRendering(true);
                VkPhysicalDeviceVulkan12Features f12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default()
                    .pNext(f13.address())
                    .timelineSemaphore(true).hostQueryReset(true)
                    .descriptorBindingSampledImageUpdateAfterBind(true)
                    .descriptorBindingStorageBufferUpdateAfterBind(true)
                    .descriptorBindingPartiallyBound(true)
                    .descriptorBindingUpdateUnusedWhilePending(true)
                    .bufferDeviceAddress(s12.bufferDeviceAddress())
                    .descriptorIndexing(s12.descriptorIndexing());
                VkPhysicalDeviceVulkan11Features f11 = VkPhysicalDeviceVulkan11Features.calloc(stack).sType$Default()
                    .pNext(f12.address()).shaderDrawParameters(true);
                VkPhysicalDeviceFeatures2 features = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default()
                    .pNext(f11.address());
                features.features().samplerAnisotropy(true).multiDrawIndirect(true).drawIndirectFirstInstance(true)
                    .fillModeNonSolid(true).independentBlend(true).fragmentStoresAndAtomics(true)
                    .vertexPipelineStoresAndAtomics(true).shaderStorageImageWriteWithoutFormat(true)
                    .shaderStorageImageExtendedFormats(true);

                PointerBuffer names = stack.mallocPointer(enable.size());
                for (String ext : enable) {
                    names.put(stack.UTF8(ext));
                }
                names.flip();
                VkDeviceQueueCreateInfo.Buffer qci = VkDeviceQueueCreateInfo.calloc(1, stack);
                qci.get(0).sType$Default().queueFamilyIndex(family).pQueuePriorities(stack.floats(1.0f));
                VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(stack).sType$Default().pNext(features.address())
                    .pQueueCreateInfos(qci).ppEnabledExtensionNames(names);
                PointerBuffer pDevice = stack.mallocPointer(1);
                VkContext.check(vkCreateDevice(pd, dci, null, pDevice), "vkCreateDevice");
                device = new VkDevice(pDevice.get(0), pd, dci, VK13.VK_API_VERSION_1_3);
                PointerBuffer pQueue = stack.mallocPointer(1);
                vkGetDeviceQueue(device, family, 0, pQueue);
                queue = new VkQueue(pQueue.get(0), device);

                LongBuffer p = stack.mallocLong(1);
                VkContext.check(vkCreateCommandPool(device, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(family), null, p),
                    "vkCreateCommandPool");
                pool = p.get(0);
                VkContext.check(vkCreateFence(device, VkFenceCreateInfo.calloc(stack).sType$Default(), null, p),
                    "vkCreateFence");
                fence = p.get(0);
            }
            rrDevice = new VkRrDevice(vk.instance(), device, queue, family);
        }

        /** Runs frames at one size and scale, like the Iris hook does each frame, and checks the result. */
        boolean run(String label, int outW, int outH, float scale, int frames, List<String> results) throws IOException {
            int renderW = (int) (long) ((float) outW * scale);
            int renderH = (int) (long) ((float) outH * scale);
            long pixels = (long) renderW * renderH;
            long plane = 4L * pixels;
            int colorFormat = VK_FORMAT_B10G11R11_UFLOAT_PACK32;
            DeviceImage color = new DeviceImage(rrDevice, "colortex0", colorFormat, outW, outH);
            Buffer normals = new Buffer(8 * pixels);
            Buffer albedo = new Buffer(8 * pixels);
            Buffer motionDepth = new Buffer(4L * MOTION_DEPTH_PLANES * pixels);
            Buffer handshake = new Buffer(RrFrame.HANDSHAKE_BYTES);
            Buffer colorStaging = new Buffer(4L * outW * outH);
            try {
                fillGuides(normals, albedo, motionDepth, renderW, renderH, plane);
                double inputMean = fillColor(colorStaging, outW, outH, renderW, renderH);
                submit(cmd -> {
                    try (MemoryStack stack = stackPush()) {
                        VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                            .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                            .newLayout(VK_IMAGE_LAYOUT_GENERAL).srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(color.image);
                        b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0,
                            null, null, b);
                    }
                });

                boolean ok = true;
                long cpuNanos = 0;
                for (int i = 0; i < frames && ok; i++) {
                    int frameCounter = 1000 + i;
                    long t0 = System.nanoTime();
                    boolean[] ran = new boolean[1];
                    submit(cmd -> {
                        // The pack rewrites colortex0 every frame; so does this.
                        copyBufferToColor(cmd, colorStaging, color, outW, outH);
                        CameraView view = new CameraView(identity(), perspective(outW, outH), 0.0, 70.0, 0.0);
                        VkRrFrame.Sources src = new VkRrFrame.Sources(color.image, colorFormat, outW, outH,
                            normals.buffer, albedo.buffer, motionDepth.buffer, handshake.buffer, true);
                        ran[0] = VkRrRuntime.get().runFrame(new VkFrameRequest(rrDevice, src, outW, outH, renderW,
                            renderH, scale, frameCounter, false, view), cmd);
                    });
                    cpuNanos += System.nanoTime() - t0;
                    if (!ran[0]) {
                        results.add(label + ": FAIL at frame " + i + ": " + RrStatus.get("RR") + " / " + RrStatus.get("NGX"));
                        ok = false;
                    }
                }
                if (!ok) {
                    return false;
                }

                IntBuffer words = handshake.mapped.asIntBuffer();
                boolean handshakeOk = words.get(0) == RrFrame.HANDSHAKE_MAGIC && words.get(1) == 1000 + frames - 1
                    && words.get(2) == renderW && words.get(3) == renderH;

                Buffer readback = new Buffer(4L * outW * outH);
                try {
                    submit(cmd -> {
                        try (MemoryStack stack = stackPush()) {
                            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                            region.imageExtent().set(outW, outH, 1);
                            vkCmdCopyImageToBuffer(cmd, color.image, VK_IMAGE_LAYOUT_GENERAL, readback.buffer, region);
                        }
                    });
                    double[] stats = outputStats(readback, outW, outH);
                    boolean finite = stats[3] == 0;
                    boolean meanOk = Math.abs(stats[0] - inputMean) < 0.2 * inputMean;
                    boolean detail = stats[1] > 0.01;
                    writePpm(readback, outW, outH, Path.of(System.getProperty("user.dir")).resolve("build")
                        .resolve("harness-vulkan").resolve("vk-rr-" + label.replace(' ', '-').toLowerCase(Locale.ROOT)
                            + ".ppm"));
                    VkRrFrame live = VkRrRuntime.get().liveFrame();
                    String timing = live == null ? "n/a" : live.timing().describe();
                    boolean pass = handshakeOk && finite && meanOk && detail;
                    results.add(String.format(Locale.ROOT, "%s %dx%d -> %dx%d: %s (handshake %s, output mean %.3f vs "
                            + "input %.3f, stddev %.3f, non-finite %d; CPU %.3f ms/frame; RR GPU %s)", label, renderW,
                        renderH, outW, outH, pass ? "PASS" : "FAIL", handshakeOk ? "ok" : "WRONG", stats[0], inputMean,
                        stats[1], (long) stats[3], cpuNanos / 1.0e6 / frames, timing));
                    return pass;
                } finally {
                    readback.close();
                }
            } finally {
                vkQueueWaitIdle(queue);
                colorStaging.close();
                handshake.close();
                motionDepth.close();
                albedo.close();
                normals.close();
                color.close();
            }
        }

        void submit(java.util.function.Consumer<VkCommandBuffer> record) {
            try (MemoryStack stack = stackPush()) {
                PointerBuffer pCmd = stack.mallocPointer(1);
                VkContext.check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(pool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pCmd),
                    "vkAllocateCommandBuffers");
                VkCommandBuffer cmd = new VkCommandBuffer(pCmd.get(0), device);
                VkContext.check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
                record.accept(cmd);
                VkContext.check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
                VkContext.check(vkResetFences(device, fence), "vkResetFences");
                VkContext.check(vkQueueSubmit(queue, VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(pCmd),
                    fence), "vkQueueSubmit");
                VkContext.check(vkWaitForFences(device, fence, true, 5_000_000_000L), "vkWaitForFences");
                vkFreeCommandBuffers(device, pool, cmd);
            }
        }

        void copyBufferToColor(VkCommandBuffer cmd, Buffer staging, DeviceImage color, int w, int h) {
            try (MemoryStack stack = stackPush()) {
                VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, mb,
                    null, null);
                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                region.imageExtent().set(w, h, 1);
                vkCmdCopyBufferToImage(cmd, staging.buffer, color.image, VK_IMAGE_LAYOUT_GENERAL, region);
                mb.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT
                    | VK_ACCESS_MEMORY_WRITE_BIT);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, mb,
                    null, null);
            }
        }

        /** A host-visible buffer with the usages Iris's storage buffers have on Vulkan. */
        final class Buffer implements AutoCloseable {
            final long buffer;
            final long memory;
            final ByteBuffer mapped;

            Buffer(long size) {
                try (MemoryStack stack = stackPush()) {
                    LongBuffer p = stack.mallocLong(1);
                    VkContext.check(vkCreateBuffer(device, VkBufferCreateInfo.calloc(stack).sType$Default().size(size)
                        .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                            | VK_BUFFER_USAGE_TRANSFER_DST_BIT).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, p),
                        "vkCreateBuffer");
                    buffer = p.get(0);
                    VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
                    vkGetBufferMemoryRequirements(device, buffer, req);
                    VkContext.check(vkAllocateMemory(device, VkMemoryAllocateInfo.calloc(stack).sType$Default()
                        .allocationSize(req.size()).memoryTypeIndex(rrDevice.findMemoryType(req.memoryTypeBits(),
                            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)), null, p),
                        "vkAllocateMemory");
                    memory = p.get(0);
                    VkContext.check(vkBindBufferMemory(device, buffer, memory, 0), "vkBindBufferMemory");
                    PointerBuffer pData = stack.mallocPointer(1);
                    VkContext.check(vkMapMemory(device, memory, 0, size, 0, pData), "vkMapMemory");
                    mapped = pData.getByteBuffer(0, (int) size).order(ByteOrder.nativeOrder());
                }
            }

            @Override
            public void close() {
                vkUnmapMemory(device, memory);
                vkDestroyBuffer(device, buffer, null);
                vkFreeMemory(device, memory, null);
            }
        }

        @Override
        public void close() {
            if (device != null) {
                vkDeviceWaitIdle(device);
                rrDevice.close();
                vkDestroyFence(device, fence, null);
                vkDestroyCommandPool(device, pool, null);
                vkDestroyDevice(device, null);
            }
            vk.close();
        }
    }

    /** Guides of a flat lit wall: up-facing normals, constant albedo, no motion, depth 20, hit distance 5. */
    private static void fillGuides(Harness.Buffer normals, Harness.Buffer albedo, Harness.Buffer motionDepth, int w,
                                   int h, long plane) {
        long pixels = (long) w * h;
        short one = Float.floatToFloat16(1.0f);
        short half = Float.floatToFloat16(0.5f);
        for (long i = 0; i < pixels; i++) {
            int o = (int) (8 * i);
            normals.mapped.putShort(o, (short) 0).putShort(o + 2, (short) 0).putShort(o + 4, one).putShort(o + 6, half);
            albedo.mapped.putInt((int) (4 * i), 0xFF7896B4);
            albedo.mapped.putInt((int) (plane + 4 * i), 0xFF0A0A0A);
            motionDepth.mapped.putInt((int) (4 * i), 0);
            motionDepth.mapped.putFloat((int) (plane + 4 * i), 20.0f);
            motionDepth.mapped.putFloat((int) (2 * plane + 4 * i), 5.0f);
        }
    }

    /**
     * A checkerboard of 16-pixel cells in the render rectangle of an R11G11B10F colortex0 (texel rows from
     * 0, where Iris's render rectangle starts); the rest is black. Returns the mean of the rectangle.
     */
    private static double fillColor(Harness.Buffer staging, int outW, int outH, int renderW, int renderH) {
        double sum = 0;
        for (int y = 0; y < outH; y++) {
            for (int x = 0; x < outW; x++) {
                float v = 0.0f;
                if (x < renderW && y < renderH) {
                    v = (((x >> 4) + (y >> 4)) & 1) == 0 ? 0.2f : 0.8f;
                    sum += v;
                }
                staging.mapped.putInt(4 * (y * outW + x), packB10G11R11(v, v, v));
            }
        }
        return sum / ((double) renderW * renderH);
    }

    /** {mean, standard deviation, max, non-finite count} of the green channel of an R11G11B10F image. */
    private static double[] outputStats(Harness.Buffer readback, int w, int h) {
        double sum = 0;
        double sq = 0;
        double max = 0;
        long bad = 0;
        long n = (long) w * h;
        for (int i = 0; i < n; i++) {
            float g = unpackG(readback.mapped.getInt(4 * i));
            if (!Float.isFinite(g)) {
                bad++;
                continue;
            }
            sum += g;
            sq += (double) g * g;
            max = Math.max(max, g);
        }
        double mean = sum / n;
        return new double[] {mean, Math.sqrt(Math.max(0, sq / n - mean * mean)), max, bad};
    }

    static int packB10G11R11(float r, float g, float b) {
        int rr = (Float.floatToFloat16(r) & 0x7FFF) >> 4;
        int gg = (Float.floatToFloat16(g) & 0x7FFF) >> 4;
        int bb = (Float.floatToFloat16(b) & 0x7FFF) >> 5;
        return rr | (gg << 11) | (bb << 22);
    }

    static float unpackR(int bits) {
        return Float.float16ToFloat((short) ((bits & 0x7FF) << 4));
    }

    static float unpackG(int bits) {
        return Float.float16ToFloat((short) (((bits >>> 11) & 0x7FF) << 4));
    }

    static float unpackB(int bits) {
        return Float.float16ToFloat((short) (((bits >>> 22) & 0x3FF) << 5));
    }

    private static void writePpm(Harness.Buffer readback, int w, int h, Path file) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream out = Files.newOutputStream(file)) {
            out.write(("P6\n" + w + " " + h + "\n255\n").getBytes());
            byte[] row = new byte[3 * w];
            // Texel row 0 is the bottom of the image in the pack's (OpenGL-style) convention.
            for (int y = h - 1; y >= 0; y--) {
                for (int x = 0; x < w; x++) {
                    int bits = readback.mapped.getInt(4 * (y * w + x));
                    row[3 * x] = toByte(unpackR(bits));
                    row[3 * x + 1] = toByte(unpackG(bits));
                    row[3 * x + 2] = toByte(unpackB(bits));
                }
                out.write(row);
            }
        }
    }

    private static byte toByte(float v) {
        return (byte) Math.round(Math.max(0.0f, Math.min(1.0f, v)) * 255.0f);
    }

    private static float[] identity() {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    /** A column-major OpenGL perspective projection, 70 degrees vertical, near 0.05, far 1024. */
    private static float[] perspective(int w, int h) {
        float f = (float) (1.0 / Math.tan(Math.toRadians(70.0) / 2.0));
        float aspect = (float) w / h;
        float n = 0.05f;
        float far = 1024.0f;
        return new float[] {f / aspect, 0, 0, 0, 0, f, 0, 0, 0, 0, (far + n) / (n - far), -1, 0, 0,
            2 * far * n / (n - far), 0};
    }

    private static Set<String> instanceExtensionNames() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.mallocInt(1);
            vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, null);
            try (VkExtensionProperties.Buffer props = VkExtensionProperties.malloc(count.get(0))) {
            vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, props);
            Set<String> names = new LinkedHashSet<>();
            for (VkExtensionProperties p : props) {
                names.add(p.extensionNameString());
            }
            return names;
            }
        }
    }

    private static Set<String> deviceExtensionNames(VkPhysicalDevice pd) {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.mallocInt(1);
            vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, null);
            try (VkExtensionProperties.Buffer props = VkExtensionProperties.malloc(count.get(0))) {
            vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, props);
            Set<String> names = new LinkedHashSet<>();
            for (VkExtensionProperties p : props) {
                names.add(p.extensionNameString());
            }
            return names;
            }
        }
    }
}
