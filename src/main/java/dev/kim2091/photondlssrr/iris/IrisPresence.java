package dev.kim2091.photondlssrr.iris;

import net.fabricmc.loader.api.FabricLoader;

/** Whether Iris is loaded and which build it is, checked without loading any Iris class. */
public final class IrisPresence {
    /** The Iris 1.11 build (OpenGL only) that the main config's Iris mixins are written for. */
    public static final String BUILT_FOR = "1.11.7";
    /** The Iris 1.12 build (OpenGL or Vulkan backend) that the Iris 1.12 config is written for. */
    public static final String BUILT_FOR_1_12 = "1.12.0";
    public static final boolean LOADED = FabricLoader.getInstance().isModLoaded("iris");
    /**
     * True for the Iris 1.12 build, recognised by its Vulkan backend classes. One Iris 1.12 jar runs on either
     * Minecraft backend, and which one is live is known only once Minecraft's device exists. The main config's
     * Iris 1.11.7-only mixins apply only when this is false, the Iris 1.12 config only when it is true.
     */
    public static final boolean IRIS_1_12 = LOADED && hasVulkanBackend();

    private IrisPresence() {
    }

    /** The loaded Iris version, or null. */
    public static String version() {
        return FabricLoader.getInstance().getModContainer("iris")
            .map(c -> c.getMetadata().getVersion().getFriendlyString())
            .orElse(null);
    }

    /** The Iris version the mixins for the loaded build are written for. */
    public static String builtFor() {
        return IRIS_1_12 ? BUILT_FOR_1_12 : BUILT_FOR;
    }

    private static boolean hasVulkanBackend() {
        return FabricLoader.getInstance().getModContainer("iris")
            .map(c -> c.findPath("net/irisshaders/iris/vulkan/VulkanCommandBridge.class").isPresent())
            .orElse(false);
    }
}
