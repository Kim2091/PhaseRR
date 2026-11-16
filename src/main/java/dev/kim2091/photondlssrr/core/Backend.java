package dev.kim2091.photondlssrr.core;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;

/** Which graphics backend Minecraft runs on, read from its device once the device exists. */
public final class Backend {
    private static volatile Boolean vulkan;

    private Backend() {
    }

    /** True when Minecraft's device is the Vulkan backend; false on OpenGL and before the device exists. */
    public static boolean isVulkan() {
        Boolean v = vulkan;
        if (v != null) {
            return v;
        }
        try {
            GpuDevice device = RenderSystem.tryGetDevice();
            if (device == null) {
                return false;
            }
            v = "Vulkan".equalsIgnoreCase(device.getDeviceInfo().backendName());
        } catch (Throwable t) {
            v = false;
        }
        vulkan = v;
        return v;
    }
}
