package dev.kim2091.photondlssrr.fg;

/**
 * Experimental, off unless the environment has PHASERR_REFLEX_IDS=1: ties Minecraft's GPU work and the real
 * frame's present to the Reflex frame id. The device gets the presentId feature, each of Minecraft's queue
 * submissions of a marked frame carries VkLatencySubmissionPresentIdNV (VulkanQueueSubmissionFgMixin), and
 * the shim's present of the real frame carries VkPresentIdKHR (FG_START_PRESENT_ID). The first Reflex build
 * did neither, its driver report stayed empty and the sleep stayed near 0 ms; this is the test of whether
 * the driver needs them.
 */
public final class FgReflexIds {
    public static final boolean ENABLED = "1".equals(System.getenv("PHASERR_REFLEX_IDS"));

    private static long current;

    private FgReflexIds() {
    }

    /** The Reflex frame id Minecraft's submissions belong to now, 0 for none. Render thread. */
    public static long current() {
        return ENABLED ? current : 0;
    }

    static void set(long frameId) {
        current = frameId;
    }
}
