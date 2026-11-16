package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;

/** A persistently mapped host-visible, host-coherent buffer for uploads and readbacks. */
public final class HostBuffer implements AutoCloseable {
    private final VkContext ctx;
    public final long buffer;
    private final long memory;
    public final long size;
    public final ByteBuffer mapped;

    public HostBuffer(VkContext ctx, long size, int usage) {
        this.ctx = ctx;
        this.size = size;
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
                .sType$Default()
                .size(size)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuf = stack.mallocLong(1);
            VkContext.check(vkCreateBuffer(ctx.device(), bci, null, pBuf), "vkCreateBuffer");
            buffer = pBuf.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(ctx.device(), buffer, req);
            VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
                .sType$Default()
                .allocationSize(req.size())
                .memoryTypeIndex(ctx.findMemoryType(req.memoryTypeBits(),
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT));
            LongBuffer pMem = stack.mallocLong(1);
            VkContext.check(vkAllocateMemory(ctx.device(), mai, null, pMem), "vkAllocateMemory(host)");
            memory = pMem.get(0);
            VkContext.check(vkBindBufferMemory(ctx.device(), buffer, memory, 0), "vkBindBufferMemory");
            PointerBuffer pData = stack.mallocPointer(1);
            VkContext.check(vkMapMemory(ctx.device(), memory, 0, size, 0, pData), "vkMapMemory");
            mapped = pData.getByteBuffer(0, (int) size);
        }
    }

    @Override
    public void close() {
        vkUnmapMemory(ctx.device(), memory);
        vkDestroyBuffer(ctx.device(), buffer, null);
        vkFreeMemory(ctx.device(), memory, null);
    }
}
