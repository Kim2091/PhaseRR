package dev.kim2091.photondlssrr.gl;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.GL_PACK_IMAGE_HEIGHT;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_PACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL12.GL_UNPACK_IMAGE_HEIGHT;
import static org.lwjgl.opengl.GL12.GL_UNPACK_SKIP_IMAGES;
import static org.lwjgl.opengl.GL31.GL_COPY_READ_BUFFER;
import static org.lwjgl.opengl.GL31.GL_COPY_WRITE_BUFFER;
import static org.lwjgl.opengl.GL30.*;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.HexFormat;

import dev.kim2091.photondlssrr.vk.ExternalHandles;

import org.lwjgl.opengl.EXTMemoryObject;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.MemoryStack;

/** GL side of the interop: extension checks, device UUID, state save/restore, blits and readback. */
public final class GlInterop {
    private GlInterop() {
    }

    /** memoryObjectImport and semaphoreImport are the platform's import extensions (win32 or fd). */
    public record Info(String vendor, String renderer, String version, boolean memoryObject,
                       boolean memoryObjectImport, boolean semaphore, boolean semaphoreImport,
                       byte[] deviceUuid, int deviceUuidCount) {
        public boolean interopReady() {
            return memoryObject && memoryObjectImport && semaphore && semaphoreImport && deviceUuid != null;
        }

        public String uuidHex() {
            return deviceUuid == null ? "none" : HexFormat.of().formatHex(deviceUuid);
        }
    }

    public static Info probe() {
        GLCapabilities caps = GL.getCapabilities();
        String vendor = glGetString(GL_VENDOR);
        String renderer = glGetString(GL_RENDERER);
        String version = glGetString(GL_VERSION);
        byte[] uuid = null;
        int uuidCount = 0;
        if (caps.GL_EXT_memory_object || caps.GL_EXT_semaphore) {
            drainErrors();
            uuidCount = glGetInteger(EXTMemoryObject.GL_NUM_DEVICE_UUIDS_EXT);
            if (uuidCount > 0) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    ByteBuffer buf = stack.calloc(EXTMemoryObject.GL_UUID_SIZE_EXT);
                    EXTMemoryObject.glGetUnsignedBytei_vEXT(EXTMemoryObject.GL_DEVICE_UUID_EXT, 0, buf);
                    if (glGetError() == GL_NO_ERROR) {
                        uuid = new byte[EXTMemoryObject.GL_UUID_SIZE_EXT];
                        buf.get(uuid);
                    }
                }
            }
        }
        return new Info(vendor, renderer, version, caps.GL_EXT_memory_object, ExternalHandles.glMemoryImport(caps),
            caps.GL_EXT_semaphore, ExternalHandles.glSemaphoreImport(caps), uuid, uuidCount);
    }

    /** Returns and clears pending GL errors; 0 when there were none. */
    public static int drainErrors() {
        int first = GL_NO_ERROR;
        for (int i = 0; i < 16; i++) {
            int e = glGetError();
            if (e == GL_NO_ERROR) {
                break;
            }
            if (first == GL_NO_ERROR) {
                first = e;
            }
        }
        return first;
    }

    /** GL state touched by the interop code, captured and put back exactly. */
    public static final class SavedState implements AutoCloseable {
        private final int readFbo;
        private final int drawFbo;
        private final boolean scissor;
        private final boolean srgb;
        private final int activeTexture;
        private final int texture2d;
        private final int packBuffer;
        private final int packRowLength;
        private final int packSkipRows;
        private final int packSkipPixels;
        private final int packAlignment;
        private final int packImageHeight;
        private final int unpackBuffer;
        private final int unpackRowLength;
        private final int unpackSkipRows;
        private final int unpackSkipPixels;
        private final int unpackAlignment;
        private final int unpackImageHeight;
        private final int unpackSkipImages;
        private final int copyReadBuffer;
        private final int copyWriteBuffer;
        private final boolean[] colorMask = new boolean[4];
        private final boolean rasterizerDiscard;

        public SavedState() {
            readFbo = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
            drawFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
            scissor = glIsEnabled(GL_SCISSOR_TEST);
            srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
            rasterizerDiscard = glIsEnabled(GL_RASTERIZER_DISCARD);
            activeTexture = glGetInteger(org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE);
            texture2d = glGetInteger(GL_TEXTURE_BINDING_2D);
            packBuffer = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
            packRowLength = glGetInteger(GL_PACK_ROW_LENGTH);
            packSkipRows = glGetInteger(GL_PACK_SKIP_ROWS);
            packSkipPixels = glGetInteger(GL_PACK_SKIP_PIXELS);
            packAlignment = glGetInteger(GL_PACK_ALIGNMENT);
            packImageHeight = glGetInteger(GL_PACK_IMAGE_HEIGHT);
            unpackBuffer = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
            unpackRowLength = glGetInteger(GL_UNPACK_ROW_LENGTH);
            unpackSkipRows = glGetInteger(GL_UNPACK_SKIP_ROWS);
            unpackSkipPixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
            unpackAlignment = glGetInteger(GL_UNPACK_ALIGNMENT);
            unpackImageHeight = glGetInteger(GL_UNPACK_IMAGE_HEIGHT);
            unpackSkipImages = glGetInteger(GL_UNPACK_SKIP_IMAGES);
            copyReadBuffer = glGetInteger(GL_COPY_READ_BUFFER);
            copyWriteBuffer = glGetInteger(GL_COPY_WRITE_BUFFER);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer mask = stack.malloc(4);
                glGetBooleanv(GL_COLOR_WRITEMASK, mask);
                for (int i = 0; i < 4; i++) {
                    colorMask[i] = mask.get(i) != 0;
                }
            }
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_FRAMEBUFFER_SRGB);
            glDisable(GL_RASTERIZER_DISCARD);
        }

        @Override
        public void close() {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, readFbo);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFbo);
            setEnabled(GL_SCISSOR_TEST, scissor);
            setEnabled(GL_FRAMEBUFFER_SRGB, srgb);
            setEnabled(GL_RASTERIZER_DISCARD, rasterizerDiscard);
            org.lwjgl.opengl.GL13.glActiveTexture(activeTexture);
            glBindTexture(GL_TEXTURE_2D, texture2d);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffer);
            glPixelStorei(GL_PACK_ROW_LENGTH, packRowLength);
            glPixelStorei(GL_PACK_SKIP_ROWS, packSkipRows);
            glPixelStorei(GL_PACK_SKIP_PIXELS, packSkipPixels);
            glPixelStorei(GL_PACK_ALIGNMENT, packAlignment);
            glPixelStorei(GL_PACK_IMAGE_HEIGHT, packImageHeight);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpackBuffer);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, unpackRowLength);
            glPixelStorei(GL_UNPACK_SKIP_ROWS, unpackSkipRows);
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, unpackSkipPixels);
            glPixelStorei(GL_UNPACK_ALIGNMENT, unpackAlignment);
            glPixelStorei(GL_UNPACK_IMAGE_HEIGHT, unpackImageHeight);
            glPixelStorei(GL_UNPACK_SKIP_IMAGES, unpackSkipImages);
            glBindBuffer(GL_COPY_READ_BUFFER, copyReadBuffer);
            glBindBuffer(GL_COPY_WRITE_BUFFER, copyWriteBuffer);
            glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
        }

        private static void setEnabled(int cap, boolean on) {
            if (on) {
                glEnable(cap);
            } else {
                glDisable(cap);
            }
        }
    }

    /** Clears colour attachment 0 of fbo. Call inside a SavedState. */
    public static void clear(int fbo, float r, float g, float b, float a) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
        glColorMask(true, true, true, true);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer c = stack.floats(r, g, b, a);
            glClearBufferfv(GL_COLOR, 0, c);
        }
    }

    /**
     * Blits colour attachment 0 of srcFbo into the given rect of dstFbo. flipY draws image row 0 at the top,
     * which is how Vulkan-written images are meant to be seen. Call inside a SavedState.
     */
    public static void blit(int srcFbo, int srcW, int srcH, int dstFbo, int x, int y, int w, int h, boolean flipY) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, srcFbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, dstFbo);
        int y0 = flipY ? y + h : y;
        int y1 = flipY ? y : y + h;
        glBlitFramebuffer(0, 0, srcW, srcH, x, y0, x + w, y1, GL_COLOR_BUFFER_BIT, GL_LINEAR);
    }

    /** Reads one RGBA float pixel from colour attachment 0 of fbo. Stalls; for self-tests only. */
    public static float[] readPixel(int fbo, int x, int y) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
        glPixelStorei(GL_PACK_ALIGNMENT, 4);
        glPixelStorei(GL_PACK_IMAGE_HEIGHT, 0);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer px = stack.mallocFloat(4);
            glReadPixels(x, y, 1, 1, GL_RGBA, GL_FLOAT, px);
            return new float[] {px.get(0), px.get(1), px.get(2), px.get(3)};
        }
    }

    public static String errorName(int e) {
        return switch (e) {
            case GL_NO_ERROR -> "GL_NO_ERROR";
            case GL_INVALID_ENUM -> "GL_INVALID_ENUM";
            case GL_INVALID_VALUE -> "GL_INVALID_VALUE";
            case GL_INVALID_OPERATION -> "GL_INVALID_OPERATION";
            case GL_OUT_OF_MEMORY -> "GL_OUT_OF_MEMORY";
            case GL_INVALID_FRAMEBUFFER_OPERATION -> "GL_INVALID_FRAMEBUFFER_OPERATION";
            default -> "0x" + Integer.toHexString(e);
        };
    }
}
