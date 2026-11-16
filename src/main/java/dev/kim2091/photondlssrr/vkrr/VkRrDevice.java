package dev.kim2091.photondlssrr.vkrr;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.function.Consumer;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * A Vulkan device someone else owns (Minecraft's, or the harness's), as the Vulkan RR path uses it: the
 * handles NGX gets, the queue for one-off setup submits, memory types and timestamp properties. The only
 * objects it creates are a command pool and a fence for those setup submits. All calls are made on the
 * thread that records and submits to the queue.
 */
public final class VkRrDevice implements AutoCloseable {
    private final VkInstance instance;
    private final VkPhysicalDevice physicalDevice;
    private final VkDevice device;
    private final VkQueue queue;
    private final int queueFamily;
    private VkPhysicalDeviceMemoryProperties memoryProperties;
    private float timestampPeriodNs;
    private int timestampValidBits;
    private String name;
    private long commandPool = VK_NULL_HANDLE;
    private long fence = VK_NULL_HANDLE;

    public VkRrDevice(VkInstance instance, VkDevice device, VkQueue queue, int queueFamily) {
        this.instance = instance;
        this.device = device;
        this.physicalDevice = device.getPhysicalDevice();
        this.queue = queue;
        this.queueFamily = queueFamily;
        try (MemoryStack stack = stackPush()) {
            memoryProperties = VkPhysicalDeviceMemoryProperties.calloc();
            vkGetPhysicalDeviceMemoryProperties(physicalDevice, memoryProperties);
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(physicalDevice, props);
            timestampPeriodNs = props.limits().timestampPeriod();
            name = props.deviceNameString();
            IntBuffer count = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, null);
            VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, families);
            timestampValidBits = queueFamily < families.capacity() ? families.get(queueFamily).timestampValidBits() : 0;

            LongBuffer pPool = stack.mallocLong(1);
            check(vkCreateCommandPool(device, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT).queueFamilyIndex(queueFamily), null, pPool),
                "vkCreateCommandPool");
            commandPool = pPool.get(0);
            LongBuffer pFence = stack.mallocLong(1);
            check(vkCreateFence(device, VkFenceCreateInfo.calloc(stack).sType$Default(), null, pFence), "vkCreateFence");
            fence = pFence.get(0);
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    public VkInstance instance() { return instance; }
    public VkPhysicalDevice physicalDevice() { return physicalDevice; }
    public VkDevice device() { return device; }
    public int queueFamily() { return queueFamily; }
    public float timestampPeriodNs() { return timestampPeriodNs; }
    public int timestampValidBits() { return timestampValidBits; }
    public String name() { return name; }

    public long vkGetInstanceProcAddr() {
        return VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
    }

    public long vkGetDeviceProcAddr() {
        return VK10.vkGetInstanceProcAddr(instance, "vkGetDeviceProcAddr");
    }

    /** Records into a fresh command buffer, submits it alone on the queue and waits for it on the CPU. */
    public void submitOnce(Consumer<VkCommandBuffer> record) {
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pCmd = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pCmd),
                "vkAllocateCommandBuffers");
            VkCommandBuffer cmd = new VkCommandBuffer(pCmd.get(0), device);
            try {
                check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
                record.accept(cmd);
                check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
                check(vkResetFences(device, fence), "vkResetFences");
                check(vkQueueSubmit(queue, VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(pCmd), fence),
                    "vkQueueSubmit");
                check(vkWaitForFences(device, fence, true, 5_000_000_000L), "vkWaitForFences");
            } finally {
                vkFreeCommandBuffers(device, commandPool, cmd);
            }
        }
    }

    /** Waits on the CPU until the queue has finished everything submitted to it. */
    public void waitQueueIdle() {
        vkQueueWaitIdle(queue);
    }

    public int findMemoryType(int typeBits, int required) {
        for (int i = 0; i < memoryProperties.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) != 0
                && (memoryProperties.memoryTypes(i).propertyFlags() & required) == required) {
                return i;
            }
        }
        throw new IllegalStateException("no memory type for bits 0x" + Integer.toHexString(typeBits)
            + " with flags 0x" + Integer.toHexString(required));
    }

    /** Whether optimal-tiling images of this format can be blit sources and destinations. */
    public boolean canBlit(int format) {
        try (MemoryStack stack = stackPush()) {
            VkFormatProperties props = VkFormatProperties.calloc(stack);
            vkGetPhysicalDeviceFormatProperties(physicalDevice, format, props);
            int need = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT;
            return (props.optimalTilingFeatures() & need) == need;
        }
    }

    @Override
    public void close() {
        if (fence != VK_NULL_HANDLE) {
            vkDestroyFence(device, fence, null);
            fence = VK_NULL_HANDLE;
        }
        if (commandPool != VK_NULL_HANDLE) {
            vkDestroyCommandPool(device, commandPool, null);
            commandPool = VK_NULL_HANDLE;
        }
        if (memoryProperties != null) {
            memoryProperties.free();
            memoryProperties = null;
        }
    }

    public static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: VkResult " + result);
        }
    }
}
