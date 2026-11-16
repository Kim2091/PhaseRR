package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

import java.nio.LongBuffer;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.EXTSemaphoreWin32;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.VkExportSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkExternalSemaphoreProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceExternalSemaphoreInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreGetWin32HandleInfoKHR;

/** A binary Vulkan semaphore exported as an opaque Win32 handle and imported into GL. */
public final class SharedSemaphore implements AutoCloseable {
    private final VkContext ctx;
    public final long vk;
    public final int gl;

    public SharedSemaphore(VkContext ctx) {
        this.ctx = ctx;
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceExternalSemaphoreInfo info = VkPhysicalDeviceExternalSemaphoreInfo.calloc(stack)
                .sType$Default()
                .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkExternalSemaphoreProperties props = VkExternalSemaphoreProperties.calloc(stack).sType$Default();
            vkGetPhysicalDeviceExternalSemaphoreProperties(ctx.physicalDevice(), info, props);
            if ((props.externalSemaphoreFeatures() & VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT) == 0) {
                throw new IllegalStateException("opaque Win32 semaphores are not exportable on this device");
            }

            VkExportSemaphoreCreateInfo export = VkExportSemaphoreCreateInfo.calloc(stack)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            VkSemaphoreCreateInfo sci = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(export);
            LongBuffer pSem = stack.mallocLong(1);
            VkContext.check(vkCreateSemaphore(ctx.device(), sci, null, pSem), "vkCreateSemaphore");
            vk = pSem.get(0);

            VkSemaphoreGetWin32HandleInfoKHR gi = VkSemaphoreGetWin32HandleInfoKHR.calloc(stack)
                .sType$Default()
                .semaphore(vk)
                .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
            PointerBuffer pHandle = stack.mallocPointer(1);
            VkContext.check(KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(ctx.device(), gi, pHandle),
                "vkGetSemaphoreWin32HandleKHR");
            long handle = pHandle.get(0);
            try {
                gl = EXTSemaphore.glGenSemaphoresEXT();
                EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(gl, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
            } finally {
                Win32.closeHandle(handle);
            }
        }
    }

    @Override
    public void close() {
        EXTSemaphore.glDeleteSemaphoresEXT(gl);
        vkDestroySemaphore(ctx.device(), vk, null);
    }
}
