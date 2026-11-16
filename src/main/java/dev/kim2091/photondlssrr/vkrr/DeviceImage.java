package dev.kim2091.photondlssrr.vkrr;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.ngx.Ngx;

import java.nio.LongBuffer;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/** A 2D image with its own device-local allocation and a view, on a {@link VkRrDevice}. */
public final class DeviceImage implements AutoCloseable, Ngx.Image {
    public static final int RGBA16F = VK_FORMAT_R16G16B16A16_SFLOAT;
    public static final int RG16F = VK_FORMAT_R16G16_SFLOAT;
    public static final int R32F = VK_FORMAT_R32_SFLOAT;
    public static final int RGBA8 = VK_FORMAT_R8G8B8A8_UNORM;

    public static final int USAGE = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT
        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;

    private final VkDevice device;
    public final String name;
    public final int format;
    public final int width;
    public final int height;
    public final long image;
    public final long view;
    private final long memory;
    public final long allocationSize;

    public DeviceImage(VkRrDevice dev, String name, int format, int width, int height) {
        this.device = dev.device();
        this.name = name;
        this.format = format;
        this.width = width;
        this.height = height;
        long img = VK_NULL_HANDLE;
        long mem = VK_NULL_HANDLE;
        long vw = VK_NULL_HANDLE;
        try (MemoryStack stack = stackPush()) {
            VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(USAGE)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            ici.extent().set(width, height, 1);
            LongBuffer p = stack.mallocLong(1);
            VkRrDevice.check(vkCreateImage(device, ici, null, p), "vkCreateImage " + name);
            img = p.get(0);

            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetImageMemoryRequirements(device, img, req);
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType$Default()
                .allocationSize(req.size())
                .memoryTypeIndex(dev.findMemoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            VkRrDevice.check(vkAllocateMemory(device, mai, null, p), "vkAllocateMemory " + name);
            mem = p.get(0);
            VkRrDevice.check(vkBindImageMemory(device, img, mem, 0), "vkBindImageMemory " + name);

            VkImageViewCreateInfo vci = VkImageViewCreateInfo.calloc(stack)
                .sType$Default()
                .image(img)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
            vci.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            VkRrDevice.check(vkCreateImageView(device, vci, null, p), "vkCreateImageView " + name);
            vw = p.get(0);
            allocationSize = req.size();
        } catch (RuntimeException e) {
            if (vw != VK_NULL_HANDLE) vkDestroyImageView(device, vw, null);
            if (img != VK_NULL_HANDLE) vkDestroyImage(device, img, null);
            if (mem != VK_NULL_HANDLE) vkFreeMemory(device, mem, null);
            throw e;
        }
        image = img;
        memory = mem;
        view = vw;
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
        return format;
    }

    @Override
    public int imageWidth() {
        return width;
    }

    @Override
    public int imageHeight() {
        return height;
    }

    /** Frees the image; the caller makes sure no submitted work still uses it. */
    @Override
    public void close() {
        vkDestroyImageView(device, view, null);
        vkDestroyImage(device, image, null);
        vkFreeMemory(device, memory, null);
    }
}
