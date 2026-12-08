package dev.kim2091.photondlssrr.fg;

/**
 * Frame generation's low latency setting. On the Vulkan backend, when the driver has VK_NV_low_latency2,
 * ON and BOOST run NVIDIA Reflex on the mod's swapchain (BOOST also keeps the GPU's clocks up). With vsync
 * on a fixed-refresh display both also cap the real frame rate so real fps x (generated + 1) stays just
 * under the refresh rate; without Reflex (OpenGL backend, an older shim, a driver without the extension)
 * that cap is all they do.
 */
public enum FgLowLatency {
    OFF(0),
    ON(1),
    BOOST(2);

    /** fg_latency_mode's mode. */
    public final int nativeMode;

    FgLowLatency(int nativeMode) {
        this.nativeMode = nativeMode;
    }

    public static FgLowLatency parse(String s) {
        try {
            return s == null ? ON : valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return ON;
        }
    }
}
