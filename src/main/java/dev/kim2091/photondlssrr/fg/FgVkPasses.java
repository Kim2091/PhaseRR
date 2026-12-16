package dev.kim2091.photondlssrr.fg;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.vkrr.DeviceImage;
import dev.kim2091.photondlssrr.vkrr.VkRrDevice;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.*;

/**
 * The Vulkan-backend counterpart of {@link FgGl}: the passes that build DLSS-G's inputs on Minecraft's own
 * device, recorded into command buffers Minecraft submits. Every input is stored upright (row 0 at the
 * top), as NGX reads images. Minecraft's Vulkan render targets keep OpenGL's row order (its own swapchain
 * blit flips Y), and the pack's guide buffer follows them, so the conversions match the OpenGL path's.
 *
 * The compute shaders are GLSL compiled at run time with shaderc, which Minecraft's Vulkan backend ships
 * and loads for its own shaders. They need no optional device feature: depth goes to an r32f storage
 * image, the motion to a storage buffer that is copied into the RG16F image (rg16f storage images would
 * need shaderStorageImageExtendedFormats, which Minecraft does not enable), and the UI pass reads and writes
 * rgba8 images.
 *
 * Descriptor sets are per slot and rewritten only when a handle changes, after the graphics queue is idle,
 * so a set is never updated while a submitted frame still uses it.
 */
final class FgVkPasses implements AutoCloseable {
    // The OpenGL path's guide pass (FgGl.GUIDES) for Vulkan GLSL. Plane 0 of the guide buffer holds the
    // motion (two halves, render pixels, current to previous, bottom-up rows), plane 1 the linear view depth,
    // which becomes the window depth of the frame's own projection.
    private static final String GUIDES = """
        #version 450
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(std430, set = 0, binding = 0) readonly buffer Guides { uint words[]; };
        layout(set = 0, binding = 1, r32f) uniform writeonly image2D depthOut;
        layout(std430, set = 0, binding = 2) writeonly buffer Motion { uint motionOut[]; };
        layout(push_constant) uniform Push {
            ivec2 size;
            float projZ;
            float projW;
            vec2 motionSign;
        } pc;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (p.x >= pc.size.x || p.y >= pc.size.y) {
                return;
            }
            uint i = uint(p.y * pc.size.x + p.x);
            uint plane = uint(pc.size.x * pc.size.y);
            vec2 motion = unpackHalf2x16(words[i]);
            float linear = uintBitsToFloat(words[plane + i]);
            float depth = 1.0;
            if (linear > 0.0 && linear < 65000.0) {
                depth = clamp(0.5 * (pc.projW - pc.projZ * linear) / linear + 0.5, 0.0, 1.0);
            }
            ivec2 q = ivec2(p.x, pc.size.y - 1 - p.y);
            imageStore(depthOut, q, vec4(depth));
            motionOut[uint(q.y * pc.size.x + q.x)] = packHalf2x16(motion * pc.motionSign);
        }
        """;

    // A pixel the GUI changed is UI with alpha 1 and the final colour, so final = ui + (1 - a) * hudless holds.
    private static final String UI = """
        #version 450
        layout(local_size_x = 16, local_size_y = 16) in;
        layout(set = 0, binding = 0, rgba8) uniform readonly image2D colorIn;
        layout(set = 0, binding = 1, rgba8) uniform readonly image2D hudlessIn;
        layout(set = 0, binding = 2, rgba8) uniform writeonly image2D uiOut;
        layout(push_constant) uniform Push {
            ivec2 size;
        } pc;
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            if (p.x >= pc.size.x || p.y >= pc.size.y) {
                return;
            }
            vec4 c = imageLoad(colorIn, p);
            vec4 h = imageLoad(hudlessIn, p);
            vec3 d = abs(c.rgb - h.rgb);
            bool ui = max(d.r, max(d.g, d.b)) > 0.5 / 255.0;
            imageStore(uiOut, p, ui ? vec4(c.rgb, 1.0) : vec4(0.0));
        }
        """;

    private static final int GUIDES_PUSH_BYTES = 24;
    private static final int UI_PUSH_BYTES = 8;

    private final VkRrDevice dev;
    private final VkDevice device;
    private final int slots;
    private long guidesSetLayout = VK_NULL_HANDLE;
    private long uiSetLayout = VK_NULL_HANDLE;
    private long guidesLayout = VK_NULL_HANDLE;
    private long uiLayout = VK_NULL_HANDLE;
    private long guidesPipeline = VK_NULL_HANDLE;
    private long uiPipeline = VK_NULL_HANDLE;
    private long pool = VK_NULL_HANDLE;
    private final long[] guidesSets;
    private final long[] uiSets;
    private final long[][] guidesBound;
    private final long[][] uiBound;

    FgVkPasses(VkRrDevice dev, int slots) {
        this.dev = dev;
        this.device = dev.device();
        this.slots = slots;
        guidesSets = new long[slots];
        uiSets = new long[slots];
        guidesBound = new long[slots][];
        uiBound = new long[slots][];
        try (MemoryStack stack = stackPush()) {
            guidesSetLayout = setLayout(stack, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            uiSetLayout = setLayout(stack, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                VK_DESCRIPTOR_TYPE_STORAGE_IMAGE);
            guidesLayout = pipelineLayout(stack, guidesSetLayout, GUIDES_PUSH_BYTES);
            uiLayout = pipelineLayout(stack, uiSetLayout, UI_PUSH_BYTES);
            guidesPipeline = pipeline(stack, GUIDES, "guides", guidesLayout);
            uiPipeline = pipeline(stack, UI, "UI", uiLayout);

            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(2, stack);
            sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(2 * slots);
            sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(4 * slots);
            LongBuffer p = stack.mallocLong(1);
            VkRrDevice.check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                .maxSets(2 * slots).pPoolSizes(sizes), null, p), "vkCreateDescriptorPool (frame generation)");
            pool = p.get(0);
            LongBuffer layouts = stack.mallocLong(2 * slots);
            for (int i = 0; i < slots; i++) {
                layouts.put(guidesSetLayout).put(uiSetLayout);
            }
            layouts.flip();
            LongBuffer sets = stack.mallocLong(2 * slots);
            VkRrDevice.check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                .descriptorPool(pool).pSetLayouts(layouts), sets), "vkAllocateDescriptorSets (frame generation)");
            for (int i = 0; i < slots; i++) {
                guidesSets[i] = sets.get(2 * i);
                uiSets[i] = sets.get(2 * i + 1);
            }
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    private long setLayout(MemoryStack stack, int... types) {
        VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(types.length, stack);
        for (int i = 0; i < types.length; i++) {
            b.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
        }
        LongBuffer p = stack.mallocLong(1);
        VkRrDevice.check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack)
            .sType$Default().pBindings(b), null, p), "vkCreateDescriptorSetLayout (frame generation)");
        return p.get(0);
    }

    private long pipelineLayout(MemoryStack stack, long setLayout, int pushBytes) {
        VkPushConstantRange.Buffer push = VkPushConstantRange.calloc(1, stack)
            .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushBytes);
        LongBuffer p = stack.mallocLong(1);
        VkRrDevice.check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
            .pSetLayouts(stack.longs(setLayout)).pPushConstantRanges(push), null, p),
            "vkCreatePipelineLayout (frame generation)");
        return p.get(0);
    }

    private long pipeline(MemoryStack stack, String source, String name, long layout) {
        ByteBuffer spirv = compile(source, name);
        long module = VK_NULL_HANDLE;
        try {
            LongBuffer p = stack.mallocLong(1);
            VkRrDevice.check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default()
                .pCode(spirv), null, p), "vkCreateShaderModule (frame generation " + name + ")");
            module = p.get(0);
            VkComputePipelineCreateInfo.Buffer ci = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default()
                .layout(layout);
            ci.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
            VkRrDevice.check(vkCreateComputePipelines(device, VK_NULL_HANDLE, ci, null, p),
                "vkCreateComputePipelines (frame generation " + name + ")");
            return p.get(0);
        } finally {
            if (module != VK_NULL_HANDLE) {
                vkDestroyShaderModule(device, module, null);
            }
            MemoryUtil.memFree(spirv);
        }
    }

    /** GLSL to SPIR-V with shaderc; the result is a buffer the caller frees with memFree. */
    private static ByteBuffer compile(String source, String name) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        if (compiler == 0) {
            throw new IllegalStateException("shaderc_compiler_initialize failed");
        }
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = 0;
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan,
                Shaderc.shaderc_env_version_vulkan_1_0);
            result = Shaderc.shaderc_compile_into_spv(compiler, source, Shaderc.shaderc_glsl_compute_shader,
                "phaserr_fg_" + name + ".comp", "main", options);
            if (result == 0) {
                throw new IllegalStateException("shaderc returned no result for the frame generation " + name + " shader");
            }
            if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("frame generation " + name + " shader did not compile: "
                    + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memAlloc(bytes.remaining());
            MemoryUtil.memCopy(bytes, copy);
            return copy;
        } finally {
            if (result != 0) {
                Shaderc.shaderc_result_release(result);
            }
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    /**
     * Records the guide pass into cmd (Minecraft's command buffer, outside a render pass): the pack's guide
     * buffer to DLSS-G's depth (r32f) and motion (RG16F, through motionScratch). The images rest in
     * SHADER_READ_ONLY_OPTIMAL before and after.
     */
    void guides(VkCommandBuffer cmd, int slot, long guideBuffer, DeviceImage depth, long motionScratch,
                DeviceImage motion, float projZ, float projW, float signX, float signY) {
        long[] handles = {guideBuffer, depth.view, motionScratch};
        if (!Arrays.equals(handles, guidesBound[slot])) {
            dev.waitQueueIdle();
            try (MemoryStack stack = stackPush()) {
                VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(3, stack);
                w.get(0).sType$Default().dstSet(guidesSets[slot]).dstBinding(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(guideBuffer).offset(0).range(VK_WHOLE_SIZE));
                w.get(1).sType$Default().dstSet(guidesSets[slot]).dstBinding(1).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(depth.view)
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                w.get(2).sType$Default().dstSet(guidesSets[slot]).dstBinding(2).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(motionScratch).offset(0)
                        .range(VK_WHOLE_SIZE));
                vkUpdateDescriptorSets(device, w, null);
            }
            guidesBound[slot] = handles;
        }
        try (MemoryStack stack = stackPush()) {
            // The pack's writes to the guide buffer, then depth into a storage image.
            VkMemoryBarrier.Buffer before = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
            VkImageMemoryBarrier.Buffer toWrite = VkImageMemoryBarrier.calloc(1, stack);
            transition(toWrite.get(0), depth.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                0, VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0,
                before, null, toWrite);

            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, guidesPipeline);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, guidesLayout, 0,
                stack.longs(guidesSets[slot]), null);
            ByteBuffer push = stack.malloc(GUIDES_PUSH_BYTES);
            push.putInt(0, depth.width).putInt(4, depth.height).putFloat(8, projZ).putFloat(12, projW)
                .putFloat(16, signX).putFloat(20, signY);
            vkCmdPushConstants(cmd, guidesLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(cmd, (depth.width + 15) / 16, (depth.height + 15) / 16, 1);

            // Depth to its resting layout; the motion buffer into the RG16F image.
            VkBufferMemoryBarrier.Buffer scratch = VkBufferMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .buffer(motionScratch).offset(0).size(VK_WHOLE_SIZE);
            VkImageMemoryBarrier.Buffer after = VkImageMemoryBarrier.calloc(2, stack);
            transition(after.get(0), depth.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            transition(after.get(1), motion.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, scratch, after);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack).bufferOffset(0)
                .bufferRowLength(motion.width).bufferImageHeight(motion.height);
            region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.imageExtent().set(motion.width, motion.height, 1);
            vkCmdCopyBufferToImage(cmd, motionScratch, motion.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

            VkImageMemoryBarrier.Buffer rest = VkImageMemoryBarrier.calloc(1, stack);
            transition(rest.get(0), motion.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            VkMemoryBarrier.Buffer done = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, done, null, rest);
        }
    }

    /**
     * Records an upright copy of one of Minecraft's colour images (VK_IMAGE_LAYOUT_GENERAL, OpenGL row order)
     * into dst, which rests in SHADER_READ_ONLY_OPTIMAL. With ui and hudless, also builds the UI image from
     * dst and hudless. All of them end in SHADER_READ_ONLY_OPTIMAL.
     */
    void copyUpright(VkCommandBuffer cmd, int slot, long srcImage, int srcWidth, int srcHeight, DeviceImage dst,
                     DeviceImage hudless, DeviceImage ui) {
        boolean buildUi = hudless != null && ui != null;
        if (buildUi) {
            long[] handles = {dst.view, hudless.view, ui.view};
            if (!Arrays.equals(handles, uiBound[slot])) {
                dev.waitQueueIdle();
                try (MemoryStack stack = stackPush()) {
                    VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(3, stack);
                    for (int i = 0; i < 3; i++) {
                        w.get(i).sType$Default().dstSet(uiSets[slot]).dstBinding(i).descriptorCount(1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(handles[i])
                                .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
                    }
                    vkUpdateDescriptorSets(device, w, null);
                }
                uiBound[slot] = handles;
            }
        }
        try (MemoryStack stack = stackPush()) {
            VkMemoryBarrier.Buffer before = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            VkImageMemoryBarrier.Buffer toCopy = VkImageMemoryBarrier.calloc(1, stack);
            transition(toCopy.get(0), dst.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, before,
                null, toCopy);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.srcOffsets(0).set(0, 0, 0);
            blit.srcOffsets(1).set(srcWidth, srcHeight, 1);
            blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.dstOffsets(0).set(0, dst.height, 0);
            blit.dstOffsets(1).set(dst.width, 0, 1);
            boolean same = srcWidth == dst.width && srcHeight == dst.height;
            vkCmdBlitImage(cmd, srcImage, VK_IMAGE_LAYOUT_GENERAL, dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                blit, same ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);

            if (!buildUi) {
                VkImageMemoryBarrier.Buffer rest = VkImageMemoryBarrier.calloc(1, stack);
                transition(rest.get(0), dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null,
                    null, rest);
                return;
            }

            VkImageMemoryBarrier.Buffer toUi = VkImageMemoryBarrier.calloc(3, stack);
            transition(toUi.get(0), dst.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            transition(toUi.get(1), hudless.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_READ_BIT);
            transition(toUi.get(2), ui.image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, 0,
                VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, toUi);

            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, uiPipeline);
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, uiLayout, 0, stack.longs(uiSets[slot]), null);
            ByteBuffer push = stack.malloc(UI_PUSH_BYTES);
            push.putInt(0, ui.width).putInt(4, ui.height);
            vkCmdPushConstants(cmd, uiLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(cmd, (ui.width + 15) / 16, (ui.height + 15) / 16, 1);

            VkImageMemoryBarrier.Buffer rest = VkImageMemoryBarrier.calloc(3, stack);
            transition(rest.get(0), dst.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_READ_BIT);
            transition(rest.get(1), hudless.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_SHADER_READ_BIT, VK_ACCESS_SHADER_READ_BIT);
            transition(rest.get(2), ui.image, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                null, null, rest);
        }
    }

    static void transition(VkImageMemoryBarrier b, long image, int oldLayout, int newLayout, int srcAccess,
                           int dstAccess) {
        b.sType$Default()
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image);
        b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    }

    /** Frees everything; the caller makes sure no submitted work still uses it. */
    @Override
    public void close() {
        if (pool != VK_NULL_HANDLE) {
            vkDestroyDescriptorPool(device, pool, null);
            pool = VK_NULL_HANDLE;
        }
        for (long p : new long[] {guidesPipeline, uiPipeline}) {
            if (p != VK_NULL_HANDLE) {
                vkDestroyPipeline(device, p, null);
            }
        }
        guidesPipeline = uiPipeline = VK_NULL_HANDLE;
        for (long l : new long[] {guidesLayout, uiLayout}) {
            if (l != VK_NULL_HANDLE) {
                vkDestroyPipelineLayout(device, l, null);
            }
        }
        guidesLayout = uiLayout = VK_NULL_HANDLE;
        for (long l : new long[] {guidesSetLayout, uiSetLayout}) {
            if (l != VK_NULL_HANDLE) {
                vkDestroyDescriptorSetLayout(device, l, null);
            }
        }
        guidesSetLayout = uiSetLayout = VK_NULL_HANDLE;
        Arrays.fill(guidesBound, null);
        Arrays.fill(uiBound, null);
    }

    int slots() {
        return slots;
    }
}
