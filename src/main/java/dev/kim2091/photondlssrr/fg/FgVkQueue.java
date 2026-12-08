package dev.kim2091.photondlssrr.fg;

/**
 * The queue frame generation presents from on Minecraft's Vulkan backend. Minecraft creates one queue in
 * its graphics family (plus its compute and transfer queues, often in other families) and submits every
 * frame to it from the render thread; the shim's present thread needs a queue of its own, because a VkQueue
 * must not be used from two threads at once. A mixin asks Minecraft's vkCreateDevice for one more queue in
 * the graphics family (which SDL checked can present) and records it here.
 */
public final class FgVkQueue {
    private static int family = -1;
    private static int index = -1;
    private static String problem = "the mixin that adds frame generation's queue to Minecraft's Vulkan device did "
        + "not run (see the mixin lines in latest.log)";

    private FgVkQueue() {
    }

    /** Called by the device mixin: queue index in family belongs to frame generation. */
    public static synchronized void reserved(int queueFamily, int queueIndex) {
        family = queueFamily;
        index = queueIndex;
        problem = null;
    }

    /** Called by the device mixin when no queue could be added. */
    public static synchronized void unavailable(String why) {
        family = -1;
        index = -1;
        problem = why;
    }

    public static synchronized int family() {
        return family;
    }

    public static synchronized int index() {
        return index;
    }

    /** Why there is no queue for frame generation, or null. */
    public static synchronized String problem() {
        return problem;
    }
}
