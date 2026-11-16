package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.ngx.Ngx;

import java.nio.LongBuffer;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * A Vulkan image in its own exportable dedicated allocation, imported into GL as a 2D texture with a
 * framebuffer around it. Vulkan owns the memory; GL only borrows it.
 */
public final class SharedImage implements AutoCloseable, Ngx.Image {
    public enum Format {
        RGBA16F(VK_FORMAT_R16G16B16A16_SFLOAT, GL_RGBA16F, 8),
        RG16F(VK_FORMAT_R16G16_SFLOAT, GL_RG16F, 4),
        R32F(VK_FORMAT_R32_SFLOAT, GL_R32F, 4),
        RGBA8(VK_FORMAT_R8G8B8A8_UNORM, GL_RGBA8, 4);

        public final int vk;
        public final int gl;
        public final int bytesPerPixel;

        Format(int vk, int gl, int bytesPerPixel) {
            this.vk = vk;
            this.gl = gl;
            this.bytesPerPixel = bytesPerPixel;
        }
    }

    public static final int USAGE = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT
        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;

    private final VkContext ctx;
    public final String name;
    public final Format format;
    public final int width;
    public final int height;
    public final long image;
    public final long view;
    private final long memory;
    public final long allocationSize;
    public final int glMemory;
    public final int glTexture;
    public final int glFramebuffer;

    public SharedImage(VkContext ctx, String name, Format format, int width, int height) {
        this.ctx = ctx;
        this.name = name;
        this.format = format;
        this.width = width;
        this.height = height;
        VkDevice device = ctx.device();
        long img = VK_NULL_HANDLE;
        long mem = VK_NULL_HANDLE;
        long vw = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            checkExportable(stack, format);

            VkExternalMemoryImageCreateInfo ext = VkExternalMemoryImageCreateInfo.calloc(stack)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack)
                .sType$Default()
                .pNext(ext)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format.vk)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(USAGE)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ici.extent().set(width, height, 1);
            LongBuffer pImage = stack.mallocLong(1);
            VkContext.check(vkCreateImage(device, ici, null, pImage), "vkCreateImage(" + name + ")");
            img = pImage.get(0);

            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetImageMemoryRequirements(device, img, req);

            VkExportMemoryAllocateInfo export = VkExportMemoryAllocateInfo.calloc(stack)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkMemoryDedicatedAllocateInfo dedicated = VkMemoryDedicatedAllocateInfo.calloc(stack)
                .sType$Default()
                .pNext(export.address())
                .image(img);
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType$Default()
                .pNext(dedicated.address())
                .allocationSize(req.size())
                .memoryTypeIndex(ctx.findMemoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            LongBuffer pMem = stack.mallocLong(1);
            VkContext.check(vkAllocateMemory(device, mai, null, pMem), "vkAllocateMemory(" + name + ")");
            mem = pMem.get(0);
            VkContext.check(vkBindImageMemory(device, img, mem, 0), "vkBindImageMemory(" + name + ")");

            VkImageViewCreateInfo vci = VkImageViewCreateInfo.calloc(stack)
                .sType$Default()
                .image(img)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format.vk);
            vci.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            LongBuffer pView = stack.mallocLong(1);
            VkContext.check(vkCreateImageView(device, vci, null, pView), "vkCreateImageView(" + name + ")");
            vw = pView.get(0);

            VkMemoryGetWin32HandleInfoKHR gi = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
                .sType$Default()
                .memory(mem)
                .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pHandle = stack.mallocPointer(1);
            VkContext.check(KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(device, gi, pHandle),
                "vkGetMemoryWin32HandleKHR(" + name + ")");
            long handle = pHandle.get(0);

            int glMem;
            int tex;
            int fbo;
            try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
                // The error check below covers only the import, so errors left by other GL code are cleared first.
                int pending = GlInterop.drainErrors();
                if (pending != GL_NO_ERROR) {
                    RrLog.warn("Cleared " + GlInterop.errorName(pending) + " left pending by other GL code before "
                        + "the GL import of " + name);
                }
                glMem = EXTMemoryObject.glCreateMemoryObjectsEXT();
                EXTMemoryObject.glMemoryObjectParameteriEXT(glMem, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, GL_TRUE);
                EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(glMem, req.size(),
                    EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);

                tex = glGenTextures();
                glBindTexture(GL_TEXTURE_2D, tex);
                glTexParameteri(GL_TEXTURE_2D, EXTMemoryObject.GL_TEXTURE_TILING_EXT, EXTMemoryObject.GL_OPTIMAL_TILING_EXT);
                EXTMemoryObject.glTexStorageMem2DEXT(GL_TEXTURE_2D, 1, format.gl, width, height, glMem, 0);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, org.lwjgl.opengl.GL12.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, org.lwjgl.opengl.GL12.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);

                fbo = glGenFramebuffers();
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
                glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
                int status = glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER);
                int err = GlInterop.drainErrors();
                if (err != GL_NO_ERROR || status != GL_FRAMEBUFFER_COMPLETE) {
                    glDeleteFramebuffers(fbo);
                    glDeleteTextures(tex);
                    EXTMemoryObject.glDeleteMemoryObjectsEXT(glMem);
                    throw new IllegalStateException("GL import of " + name + " failed: " + GlInterop.errorName(err)
                        + ", framebuffer status 0x" + Integer.toHexString(status));
                }
            } finally {
                Win32.closeHandle(handle);
            }
            this.image = img;
            this.memory = mem;
            this.view = vw;
            this.allocationSize = req.size();
            this.glMemory = glMem;
            this.glTexture = tex;
            this.glFramebuffer = fbo;
        } catch (RuntimeException e) {
            if (vw != VK_NULL_HANDLE) vkDestroyImageView(device, vw, null);
            if (img != VK_NULL_HANDLE) vkDestroyImage(device, img, null);
            if (mem != VK_NULL_HANDLE) vkFreeMemory(device, mem, null);
            throw e;
        }
    }

    private void checkExportable(MemoryStack stack, Format format) {
        VkPhysicalDeviceExternalImageFormatInfo extInfo = VkPhysicalDeviceExternalImageFormatInfo.calloc(stack)
            .sType$Default()
            .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        VkPhysicalDeviceImageFormatInfo2 info = VkPhysicalDeviceImageFormatInfo2.calloc(stack)
            .sType$Default()
            .pNext(extInfo)
            .format(format.vk)
            .type(VK_IMAGE_TYPE_2D)
            .tiling(VK_IMAGE_TILING_OPTIMAL)
            .usage(USAGE);
        VkExternalImageFormatProperties extProps = VkExternalImageFormatProperties.calloc(stack).sType$Default();
        VkImageFormatProperties2 props = VkImageFormatProperties2.calloc(stack).sType$Default().pNext(extProps);
        int r = vkGetPhysicalDeviceImageFormatProperties2(ctx.physicalDevice(), info, props);
        if (r != VK_SUCCESS) {
            throw new IllegalStateException(format + " with usage 0x" + Integer.toHexString(USAGE)
                + " is not supported for export (VkResult " + r + ")");
        }
        int features = extProps.externalMemoryProperties().externalMemoryFeatures();
        if ((features & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT) == 0) {
            throw new IllegalStateException(format + " memory is not exportable as an opaque Win32 handle");
        }
    }

    @Override
    public long vkImage() {
        return image;
    }

    @Override
    public long vkView() {
        return view;
    }

    @Override
    public int vkFormat() {
        return format.vk;
    }

    @Override
    public int imageWidth() {
        return width;
    }

    @Override
    public int imageHeight() {
        return height;
    }

    @Override
    public void close() {
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            glDeleteFramebuffers(glFramebuffer);
            glDeleteTextures(glTexture);
            EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
        }
        VkDevice device = ctx.device();
        vkDestroyImageView(device, view, null);
        vkDestroyImage(device, image, null);
        vkFreeMemory(device, memory, null);
    }
}
