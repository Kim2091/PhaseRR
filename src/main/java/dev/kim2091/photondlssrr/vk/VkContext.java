package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.EXTDebugUtils.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static org.lwjgl.vulkan.VK12.*;

import dev.kim2091.photondlssrr.core.RrLog;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * A private Vulkan instance and device on the same GPU as the GL context. The instance is made by
 * {@link #createInstance}; the device is added later by {@link #createDevice}, so the probe stays light.
 */
public final class VkContext implements AutoCloseable {
    public static final String KHRONOS_VALIDATION = "VK_LAYER_KHRONOS_validation";

    public record PhysicalDeviceInfo(VkPhysicalDevice handle, String name, int vendorId, int deviceType,
                                     int apiVersion, int driverVersion, byte[] uuid) {
        public String uuidHex() {
            return HexFormat.of().formatHex(uuid);
        }

        public String driverString() {
            if (vendorId == 0x10DE) {
                return ((driverVersion >>> 22) & 0x3FF) + "." + String.format("%02d", (driverVersion >>> 14) & 0xFF);
            }
            return Integer.toUnsignedString(driverVersion);
        }
    }

    private VkInstance instance;
    private long debugMessenger = VK_NULL_HANDLE;
    private VkDebugUtilsMessengerCallbackEXT debugCallback;
    private final AtomicInteger validationErrors = new AtomicInteger();
    private final AtomicInteger ngxInternalErrors = new AtomicInteger();
    private int apiVersion;
    private final List<String> instanceExtensions = new ArrayList<>();
    private final List<PhysicalDeviceInfo> physicalDevices = new ArrayList<>();
    private PhysicalDeviceInfo matched;

    private VkDevice device;
    private VkQueue queue;
    private int queueFamily = -1;
    private int queueCount;
    private long commandPool = VK_NULL_HANDLE;
    private VkCommandBuffer commandBuffer;
    private long fence = VK_NULL_HANDLE;
    private boolean submitPending;
    private final List<String> deviceExtensions = new ArrayList<>();
    private final List<String> missingNgxDeviceExtensions = new ArrayList<>();
    private VkPhysicalDeviceMemoryProperties memoryProperties;
    private float timestampPeriodNs;
    private int timestampValidBits;

    private VkContext() {
    }

    /** Creates the instance with the given extra extensions (missing ones are logged and skipped). */
    public static VkContext createInstance(List<String> wantedInstanceExtensions, boolean validation,
                                           List<String> missingOut) {
        VkContext ctx = new VkContext();
        try (MemoryStack stack = stackPush()) {
            int loaderVersion = VK.getInstanceVersionSupported();
            ctx.apiVersion = Math.min(loaderVersion, VK13.VK_API_VERSION_1_3);
            if (ctx.apiVersion < VK_API_VERSION_1_1) {
                throw new IllegalStateException("Vulkan loader is older than 1.1");
            }

            Set<String> available = instanceExtensionNames(stack);
            Set<String> enable = new LinkedHashSet<>();
            for (String ext : wantedInstanceExtensions) {
                if (available.contains(ext)) {
                    enable.add(ext);
                } else {
                    missingOut.add(ext);
                }
            }

            List<String> layers = new ArrayList<>();
            boolean debugUtils = false;
            if (validation) {
                if (hasLayer(stack, KHRONOS_VALIDATION)) {
                    layers.add(KHRONOS_VALIDATION);
                } else {
                    RrLog.warn("Vulkan validation requested, but " + KHRONOS_VALIDATION + " is not installed");
                }
                if (available.contains(VK_EXT_DEBUG_UTILS_EXTENSION_NAME)) {
                    enable.add(VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
                    debugUtils = true;
                }
            }

            VkApplicationInfo app = VkApplicationInfo.calloc(stack)
                .sType$Default()
                .pApplicationName(stack.UTF8("PhaseRR"))
                .applicationVersion(1)
                .pEngineName(stack.UTF8("PhaseRR"))
                .engineVersion(1)
                .apiVersion(ctx.apiVersion);

            PointerBuffer extNames = stack.mallocPointer(Math.max(1, enable.size()));
            for (String ext : enable) {
                extNames.put(stack.UTF8(ext));
            }
            extNames.flip();
            PointerBuffer layerNames = null;
            if (!layers.isEmpty()) {
                layerNames = stack.mallocPointer(layers.size());
                for (String l : layers) {
                    layerNames.put(stack.UTF8(l));
                }
                layerNames.flip();
            }

            VkInstanceCreateInfo ci = VkInstanceCreateInfo.calloc(stack)
                .sType$Default()
                .pApplicationInfo(app)
                .ppEnabledExtensionNames(enable.isEmpty() ? null : extNames)
                .ppEnabledLayerNames(layerNames);

            PointerBuffer pInstance = stack.mallocPointer(1);
            check(vkCreateInstance(ci, null, pInstance), "vkCreateInstance");
            ctx.instance = new VkInstance(pInstance.get(0), ci);
            ctx.instanceExtensions.addAll(enable);

            if (debugUtils) {
                ctx.installDebugMessenger(stack);
            }
            ctx.enumeratePhysicalDevices(stack);
        } catch (RuntimeException e) {
            ctx.close();
            throw e;
        }
        return ctx;
    }

    private void installDebugMessenger(MemoryStack stack) {
        debugCallback = VkDebugUtilsMessengerCallbackEXT.create((severity, types, pData, user) -> {
            VkDebugUtilsMessengerCallbackDataEXT data = VkDebugUtilsMessengerCallbackDataEXT.create(pData);
            String msg = data.pMessageString();
            if ((severity & VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT) != 0) {
                if (msg != null && msg.contains("[nv.ngx")) {
                    ngxInternalErrors.incrementAndGet();
                    RrLog.warn("[Vulkan validation, NGX-internal object] " + msg);
                } else {
                    validationErrors.incrementAndGet();
                    RrLog.error("[Vulkan validation] " + msg);
                }
            } else if ((severity & VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT) != 0) {
                RrLog.warn("[Vulkan validation] " + msg);
            }
            return VK_FALSE;
        });
        VkDebugUtilsMessengerCreateInfoEXT mci = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
            .sType$Default()
            .messageSeverity(VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT)
            .messageType(VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT | VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT)
            .pfnUserCallback(debugCallback);
        LongBuffer pMessenger = stack.mallocLong(1);
        if (vkCreateDebugUtilsMessengerEXT(instance, mci, null, pMessenger) == VK_SUCCESS) {
            debugMessenger = pMessenger.get(0);
        }
    }

    private void enumeratePhysicalDevices(MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices");
        PointerBuffer handles = stack.mallocPointer(count.get(0));
        check(vkEnumeratePhysicalDevices(instance, count, handles), "vkEnumeratePhysicalDevices");
        for (int i = 0; i < count.get(0); i++) {
            VkPhysicalDevice pd = new VkPhysicalDevice(handles.get(i), instance);
            VkPhysicalDeviceIDProperties id = VkPhysicalDeviceIDProperties.calloc(stack).sType$Default();
            VkPhysicalDeviceProperties2 props = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(id);
            vkGetPhysicalDeviceProperties2(pd, props);
            byte[] uuid = new byte[VK_UUID_SIZE];
            id.deviceUUID().get(uuid);
            VkPhysicalDeviceProperties p = props.properties();
            physicalDevices.add(new PhysicalDeviceInfo(pd, p.deviceNameString(), p.vendorID(), p.deviceType(),
                p.apiVersion(), p.driverVersion(), uuid));
        }
    }

    /** Picks the physical device whose UUID equals the GL device UUID. */
    public PhysicalDeviceInfo matchUuid(byte[] glUuid) {
        matched = null;
        if (glUuid != null) {
            for (PhysicalDeviceInfo info : physicalDevices) {
                if (Arrays.equals(info.uuid(), glUuid)) {
                    matched = info;
                    break;
                }
            }
        }
        return matched;
    }

    /**
     * Creates the device on the matched GPU with the interop extensions plus the NGX ones.
     * ngxDeviceExtensions gets (instance, physicalDevice) handles and returns the NGX list, or null.
     */
    public void createDevice(BiFunction<Long, Long, List<String>> ngxDeviceExtensions) {
        if (matched == null) {
            throw new IllegalStateException("no physical device matched the GL device UUID");
        }
        if (device != null) {
            return;
        }
        VkPhysicalDevice pd = matched.handle();
        try (MemoryStack stack = stackPush()) {
            IntBuffer qCount = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, qCount, null);
            VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(qCount.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, qCount, families);
            for (int i = 0; i < families.capacity(); i++) {
                int flags = families.get(i).queueFlags();
                if ((flags & VK_QUEUE_GRAPHICS_BIT) != 0 && (flags & VK_QUEUE_COMPUTE_BIT) != 0) {
                    queueFamily = i;
                    queueCount = Math.min(2, families.get(i).queueCount());
                    timestampValidBits = families.get(i).timestampValidBits();
                    break;
                }
            }
            if (queueFamily < 0) {
                throw new IllegalStateException("no graphics+compute queue family");
            }

            Set<String> available = deviceExtensionNames(stack, pd);
            Set<String> enable = new LinkedHashSet<>();
            for (String ext : List.of(
                KHRExternalMemory.VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
                KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME,
                KHRExternalSemaphore.VK_KHR_EXTERNAL_SEMAPHORE_EXTENSION_NAME,
                KHRExternalSemaphoreWin32.VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME)) {
                if (!available.contains(ext)) {
                    throw new IllegalStateException("device extension " + ext + " is not supported");
                }
                enable.add(ext);
            }
            List<String> ngx = ngxDeviceExtensions != null
                ? ngxDeviceExtensions.apply(instance.address(), pd.address()) : null;
            if (ngx != null) {
                for (String ext : ngx) {
                    if (available.contains(ext)) {
                        enable.add(ext);
                    } else {
                        missingNgxDeviceExtensions.add(ext);
                    }
                }
            }

            VkPhysicalDeviceVulkan12Features supported12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
            boolean has12 = apiVersion >= VK_API_VERSION_1_2 && matched.apiVersion() >= VK_API_VERSION_1_2;
            if (has12) {
                VkPhysicalDeviceFeatures2 query = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(supported12);
                vkGetPhysicalDeviceFeatures2(pd, query);
            }

            VkDeviceQueueCreateInfo.Buffer qci = VkDeviceQueueCreateInfo.calloc(1, stack);
            // Queue 1, when the family has it, belongs to the frame generation present thread.
            qci.get(0).sType$Default().queueFamilyIndex(queueFamily)
                .pQueuePriorities(queueCount > 1 ? stack.floats(1.0f, 1.0f) : stack.floats(1.0f));

            PointerBuffer extNames = stack.mallocPointer(enable.size());
            for (String ext : enable) {
                extNames.put(stack.UTF8(ext));
            }
            extNames.flip();

            VkDeviceCreateInfo dci = VkDeviceCreateInfo.calloc(stack)
                .sType$Default()
                .pQueueCreateInfos(qci)
                .ppEnabledExtensionNames(extNames);
            if (has12) {
                VkPhysicalDeviceVulkan12Features enable12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default()
                    .timelineSemaphore(supported12.timelineSemaphore())
                    .bufferDeviceAddress(supported12.bufferDeviceAddress())
                    .descriptorIndexing(supported12.descriptorIndexing());
                VkPhysicalDeviceFeatures2 features = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(enable12);
                dci.pNext(features.address());
            }

            PointerBuffer pDevice = stack.mallocPointer(1);
            check(vkCreateDevice(pd, dci, null, pDevice), "vkCreateDevice");
            device = new VkDevice(pDevice.get(0), pd, dci, apiVersion);
            deviceExtensions.addAll(enable);

            PointerBuffer pQueue = stack.mallocPointer(1);
            vkGetDeviceQueue(device, queueFamily, 0, pQueue);
            queue = new VkQueue(pQueue.get(0), device);

            VkCommandPoolCreateInfo pci = VkCommandPoolCreateInfo.calloc(stack)
                .sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                .queueFamilyIndex(queueFamily);
            LongBuffer pPool = stack.mallocLong(1);
            check(vkCreateCommandPool(device, pci, null, pPool), "vkCreateCommandPool");
            commandPool = pPool.get(0);

            VkCommandBufferAllocateInfo cai = VkCommandBufferAllocateInfo.calloc(stack)
                .sType$Default()
                .commandPool(commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1);
            PointerBuffer pCmd = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(device, cai, pCmd), "vkAllocateCommandBuffers");
            commandBuffer = new VkCommandBuffer(pCmd.get(0), device);

            LongBuffer pFence = stack.mallocLong(1);
            check(vkCreateFence(device, VkFenceCreateInfo.calloc(stack).sType$Default(), null, pFence), "vkCreateFence");
            fence = pFence.get(0);

            memoryProperties = VkPhysicalDeviceMemoryProperties.calloc();
            vkGetPhysicalDeviceMemoryProperties(pd, memoryProperties);
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(pd, props);
            timestampPeriodNs = props.limits().timestampPeriod();
        }
    }

    /** Waits for the last asynchronous submit, then resets and begins the shared command buffer. */
    public VkCommandBuffer begin() {
        waitPending();
        try (MemoryStack stack = stackPush()) {
            check(vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer");
            check(vkBeginCommandBuffer(commandBuffer, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
        }
        return commandBuffer;
    }

    /** Ends, submits with optional wait/signal semaphores, and waits on the CPU for completion. */
    public void submitAndWait(long waitSemaphore, long signalSemaphore) {
        submitAsync(waitSemaphore, signalSemaphore);
        waitPending();
    }

    /**
     * Ends and submits with optional wait/signal semaphores without waiting. The next {@link #begin} or
     * {@link #waitPending} waits for it.
     */
    public void submitAsync(long waitSemaphore, long signalSemaphore) {
        try (MemoryStack stack = stackPush()) {
            check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
            VkSubmitInfo si = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commandBuffer));
            if (waitSemaphore != VK_NULL_HANDLE) {
                si.waitSemaphoreCount(1)
                    .pWaitSemaphores(stack.longs(waitSemaphore))
                    .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));
            }
            if (signalSemaphore != VK_NULL_HANDLE) {
                si.pSignalSemaphores(stack.longs(signalSemaphore));
            }
            check(vkResetFences(device, fence), "vkResetFences");
            check(vkQueueSubmit(queue, si, fence), "vkQueueSubmit");
            submitPending = true;
        }
    }

    /** Waits on the CPU for the last submit, if one is still pending. */
    public void waitPending() {
        if (!submitPending) {
            return;
        }
        submitPending = false;
        check(vkWaitForFences(device, fence, true, 5_000_000_000L), "vkWaitForFences");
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

    public VkInstance instance() { return instance; }
    public VkDevice device() { return device; }
    public VkPhysicalDevice physicalDevice() { return matched == null ? null : matched.handle(); }
    public PhysicalDeviceInfo matched() { return matched; }
    public List<PhysicalDeviceInfo> physicalDevices() { return physicalDevices; }
    public List<String> instanceExtensions() { return instanceExtensions; }
    public List<String> deviceExtensions() { return deviceExtensions; }
    public List<String> missingNgxDeviceExtensions() { return missingNgxDeviceExtensions; }
    public int queueFamily() { return queueFamily; }
    /** Queues created in the family: 2 when queue 1 exists for frame generation. */
    public int queueCount() { return queueCount; }
    public int apiVersion() { return apiVersion; }
    /** Validation errors on the mod's own objects. */
    public int validationErrors() { return validationErrors.get(); }
    /** Validation errors that name an object NGX created itself. */
    public int ngxInternalValidationErrors() { return ngxInternalErrors.get(); }
    public boolean validationEnabled() { return debugMessenger != VK_NULL_HANDLE; }
    public float timestampPeriodNs() { return timestampPeriodNs; }
    public int timestampValidBits() { return timestampValidBits; }

    public long vkGetInstanceProcAddr() {
        return VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
    }

    public long vkGetDeviceProcAddr() {
        return VK10.vkGetInstanceProcAddr(instance, "vkGetDeviceProcAddr");
    }

    public void waitIdle() {
        if (device != null) {
            vkDeviceWaitIdle(device);
        }
    }

    @Override
    public void close() {
        if (device != null) {
            vkDeviceWaitIdle(device);
            if (fence != VK_NULL_HANDLE) {
                vkDestroyFence(device, fence, null);
            }
            if (commandPool != VK_NULL_HANDLE) {
                vkDestroyCommandPool(device, commandPool, null);
            }
            vkDestroyDevice(device, null);
            device = null;
        }
        if (memoryProperties != null) {
            memoryProperties.free();
            memoryProperties = null;
        }
        if (instance != null) {
            if (debugMessenger != VK_NULL_HANDLE) {
                vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null);
                debugMessenger = VK_NULL_HANDLE;
            }
            vkDestroyInstance(instance, null);
            instance = null;
        }
        if (debugCallback != null) {
            debugCallback.free();
            debugCallback = null;
        }
    }

    private static Set<String> instanceExtensionNames(MemoryStack stack) {
        IntBuffer count = stack.mallocInt(1);
        check(vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, null), "vkEnumerateInstanceExtensionProperties");
        try (VkExtensionProperties.Buffer props = VkExtensionProperties.malloc(count.get(0))) {
            check(vkEnumerateInstanceExtensionProperties((ByteBuffer) null, count, props), "vkEnumerateInstanceExtensionProperties");
            Set<String> names = new LinkedHashSet<>();
            for (VkExtensionProperties p : props) {
                names.add(p.extensionNameString());
            }
            return names;
        }
    }

    private static Set<String> deviceExtensionNames(MemoryStack stack, VkPhysicalDevice pd) {
        IntBuffer count = stack.mallocInt(1);
        check(vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, null), "vkEnumerateDeviceExtensionProperties");
        try (VkExtensionProperties.Buffer props = VkExtensionProperties.malloc(count.get(0))) {
            check(vkEnumerateDeviceExtensionProperties(pd, (ByteBuffer) null, count, props), "vkEnumerateDeviceExtensionProperties");
            Set<String> names = new LinkedHashSet<>();
            for (VkExtensionProperties p : props) {
                names.add(p.extensionNameString());
            }
            return names;
        }
    }

    private static boolean hasLayer(MemoryStack stack, String name) {
        IntBuffer count = stack.mallocInt(1);
        vkEnumerateInstanceLayerProperties(count, null);
        try (VkLayerProperties.Buffer props = VkLayerProperties.malloc(count.get(0))) {
            vkEnumerateInstanceLayerProperties(count, props);
            for (VkLayerProperties p : props) {
                if (p.layerNameString().equals(name)) {
                    return true;
                }
            }
            return false;
        }
    }

    public static void check(int result, String what) {
        if (result != VK_SUCCESS) {
            throw new IllegalStateException(what + " failed: VkResult " + result);
        }
    }
}
