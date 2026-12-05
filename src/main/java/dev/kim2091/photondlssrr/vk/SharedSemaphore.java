package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

import java.nio.LongBuffer;

import org.lwjgl.opengl.EXTSemaphore;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkExportSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkExternalSemaphoreProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceExternalSemaphoreInfo;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;

/** A binary Vulkan semaphore exported as an opaque Win32 handle or file descriptor and imported into GL. */
public final class SharedSemaphore implements AutoCloseable {
    private final VkContext ctx;
    public final long vk;
    public final int gl;

    public SharedSemaphore(VkContext ctx) {
        this.ctx = ctx;
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDeviceExternalSemaphoreInfo info = VkPhysicalDeviceExternalSemaphoreInfo.calloc(stack)
                .sType$Default()
                .handleType(ExternalHandles.SEMAPHORE_HANDLE_TYPE);
            VkExternalSemaphoreProperties props = VkExternalSemaphoreProperties.calloc(stack).sType$Default();
            vkGetPhysicalDeviceExternalSemaphoreProperties(ctx.physicalDevice(), info, props);
            if ((props.externalSemaphoreFeatures() & VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT) == 0) {
                throw new IllegalStateException("semaphores are not exportable as an " + ExternalHandles.HANDLE_KIND
                    + " on this device");
            }

            VkExportSemaphoreCreateInfo export = VkExportSemaphoreCreateInfo.calloc(stack)
                .sType$Default()
                .handleTypes(ExternalHandles.SEMAPHORE_HANDLE_TYPE);
            VkSemaphoreCreateInfo sci = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(export);
            LongBuffer pSem = stack.mallocLong(1);
            VkContext.check(vkCreateSemaphore(ctx.device(), sci, null, pSem), "vkCreateSemaphore");
            vk = pSem.get(0);

            long handle = ExternalHandles.exportSemaphore(ctx.device(), vk);
            boolean imported = false;
            int glSem = 0;
            try {
                while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                    // Errors left by other GL code would be blamed on the import below.
                }
                glSem = EXTSemaphore.glGenSemaphoresEXT();
                ExternalHandles.importSemaphore(glSem, handle);
                imported = GL11.glGetError() == GL11.GL_NO_ERROR;
                if (!imported) {
                    EXTSemaphore.glDeleteSemaphoresEXT(glSem);
                    vkDestroySemaphore(ctx.device(), vk, null);
                    throw new IllegalStateException("GL import of a semaphore (" + ExternalHandles.HANDLE_KIND
                        + ") failed");
                }
            } finally {
                ExternalHandles.release(handle, imported);
            }
            gl = glSem;
        }
    }

    @Override
    public void close() {
        EXTSemaphore.glDeleteSemaphoresEXT(gl);
        vkDestroySemaphore(ctx.device(), vk, null);
    }
}
