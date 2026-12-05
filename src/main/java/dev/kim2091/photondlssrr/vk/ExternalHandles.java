package dev.kim2091.photondlssrr.vk;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK11.*;

import dev.kim2091.photondlssrr.core.Platform;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.IntBuffer;
import java.util.List;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.EXTMemoryObjectFD;
import org.lwjgl.opengl.EXTMemoryObjectWin32;
import org.lwjgl.opengl.EXTSemaphoreFD;
import org.lwjgl.opengl.EXTSemaphoreWin32;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRExternalMemory;
import org.lwjgl.vulkan.KHRExternalMemoryFd;
import org.lwjgl.vulkan.KHRExternalMemoryWin32;
import org.lwjgl.vulkan.KHRExternalSemaphore;
import org.lwjgl.vulkan.KHRExternalSemaphoreFd;
import org.lwjgl.vulkan.KHRExternalSemaphoreWin32;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryGetFdInfoKHR;
import org.lwjgl.vulkan.VkMemoryGetWin32HandleInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreGetFdInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreGetWin32HandleInfoKHR;

/**
 * The platform half of the Vulkan to GL sharing: opaque Win32 handles on Windows, opaque file descriptors
 * elsewhere. A Win32 handle stays the exporter's and is closed after the GL import; a file descriptor is
 * owned by GL once the import succeeds, so it is not closed here.
 */
public final class ExternalHandles {
    private static final boolean WIN32 = Platform.WINDOWS;

    /** VkExternalMemoryHandleTypeFlagBits for the images. */
    public static final int MEMORY_HANDLE_TYPE = WIN32 ? VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT
        : VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    /** VkExternalSemaphoreHandleTypeFlagBits for the semaphores. */
    public static final int SEMAPHORE_HANDLE_TYPE = WIN32 ? VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT
        : VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;
    /** How the handles are described in messages. */
    public static final String HANDLE_KIND = WIN32 ? "opaque Win32 handle" : "opaque file descriptor";
    /** The GL extensions that import the handles. */
    public static final String GL_MEMORY_EXTENSION = WIN32 ? "GL_EXT_memory_object_win32" : "GL_EXT_memory_object_fd";
    public static final String GL_SEMAPHORE_EXTENSION = WIN32 ? "GL_EXT_semaphore_win32" : "GL_EXT_semaphore_fd";

    private static MethodHandle closeHandle;

    private ExternalHandles() {
    }

    /** The Vulkan device extensions the export needs. */
    public static List<String> deviceExtensions() {
        return List.of(
            KHRExternalMemory.VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
            WIN32 ? KHRExternalMemoryWin32.VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME
                : KHRExternalMemoryFd.VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME,
            KHRExternalSemaphore.VK_KHR_EXTERNAL_SEMAPHORE_EXTENSION_NAME,
            WIN32 ? KHRExternalSemaphoreWin32.VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME
                : KHRExternalSemaphoreFd.VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME);
    }

    public static boolean glMemoryImport(GLCapabilities caps) {
        return WIN32 ? caps.GL_EXT_memory_object_win32 : caps.GL_EXT_memory_object_fd;
    }

    public static boolean glSemaphoreImport(GLCapabilities caps) {
        return WIN32 ? caps.GL_EXT_semaphore_win32 : caps.GL_EXT_semaphore_fd;
    }

    /** Exports a device memory allocation; the result goes to importMemory, then release. */
    public static long exportMemory(VkDevice device, long memory, String name) {
        try (MemoryStack stack = stackPush()) {
            if (WIN32) {
                VkMemoryGetWin32HandleInfoKHR gi = VkMemoryGetWin32HandleInfoKHR.calloc(stack)
                    .sType$Default()
                    .memory(memory)
                    .handleType(MEMORY_HANDLE_TYPE);
                PointerBuffer pHandle = stack.mallocPointer(1);
                VkContext.check(KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(device, gi, pHandle),
                    "vkGetMemoryWin32HandleKHR(" + name + ")");
                return pHandle.get(0);
            }
            VkMemoryGetFdInfoKHR gi = VkMemoryGetFdInfoKHR.calloc(stack)
                .sType$Default()
                .memory(memory)
                .handleType(MEMORY_HANDLE_TYPE);
            IntBuffer pFd = stack.mallocInt(1);
            VkContext.check(KHRExternalMemoryFd.vkGetMemoryFdKHR(device, gi, pFd), "vkGetMemoryFdKHR(" + name + ")");
            return pFd.get(0);
        }
    }

    /** Imports an exported allocation into a GL memory object. */
    public static void importMemory(int glMemory, long size, long handle) {
        if (WIN32) {
            EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(glMemory, size,
                EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
        } else {
            EXTMemoryObjectFD.glImportMemoryFdEXT(glMemory, size, EXTMemoryObjectFD.GL_HANDLE_TYPE_OPAQUE_FD_EXT,
                (int) handle);
        }
    }

    /** Exports a semaphore; the result goes to importSemaphore, then release. */
    public static long exportSemaphore(VkDevice device, long semaphore) {
        try (MemoryStack stack = stackPush()) {
            if (WIN32) {
                VkSemaphoreGetWin32HandleInfoKHR gi = VkSemaphoreGetWin32HandleInfoKHR.calloc(stack)
                    .sType$Default()
                    .semaphore(semaphore)
                    .handleType(SEMAPHORE_HANDLE_TYPE);
                PointerBuffer pHandle = stack.mallocPointer(1);
                VkContext.check(KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(device, gi, pHandle),
                    "vkGetSemaphoreWin32HandleKHR");
                return pHandle.get(0);
            }
            VkSemaphoreGetFdInfoKHR gi = VkSemaphoreGetFdInfoKHR.calloc(stack)
                .sType$Default()
                .semaphore(semaphore)
                .handleType(SEMAPHORE_HANDLE_TYPE);
            IntBuffer pFd = stack.mallocInt(1);
            VkContext.check(KHRExternalSemaphoreFd.vkGetSemaphoreFdKHR(device, gi, pFd), "vkGetSemaphoreFdKHR");
            return pFd.get(0);
        }
    }

    /** Imports an exported semaphore into a GL semaphore object. */
    public static void importSemaphore(int glSemaphore, long handle) {
        if (WIN32) {
            EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(glSemaphore,
                EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
        } else {
            EXTSemaphoreFD.glImportSemaphoreFdEXT(glSemaphore, EXTMemoryObjectFD.GL_HANDLE_TYPE_OPAQUE_FD_EXT,
                (int) handle);
        }
    }

    /**
     * Gives up the exporter's reference once the import was attempted. A Win32 handle is closed; a file
     * descriptor belongs to GL after a successful import, and is closed only when the import did not happen.
     */
    public static void release(long handle, boolean imported) {
        if (WIN32) {
            closeWin32Handle(handle);
        } else if (!imported && handle >= 0) {
            closeFd((int) handle);
        }
    }

    private static void closeWin32Handle(long handle) {
        if (handle == 0) {
            return;
        }
        try {
            if (closeHandle == null) {
                Linker linker = Linker.nativeLinker();
                SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
                closeHandle = linker.downcallHandle(kernel32.find("CloseHandle").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
            }
            int ok = (int) closeHandle.invokeExact(MemorySegment.ofAddress(handle));
            if (ok == 0) {
                throw new IllegalStateException("CloseHandle failed");
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("CloseHandle failed", t);
        }
    }

    private static MethodHandle close;

    private static void closeFd(int fd) {
        try {
            if (close == null) {
                Linker linker = Linker.nativeLinker();
                close = linker.downcallHandle(linker.defaultLookup().find("close").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            }
            int unused = (int) close.invokeExact(fd);
        } catch (Throwable t) {
            // A leaked descriptor is not worth failing over.
        }
    }
}
