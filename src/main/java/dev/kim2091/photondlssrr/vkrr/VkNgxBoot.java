package dev.kim2091.photondlssrr.vkrr;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.fg.FgNative;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The shim as the Vulkan backend needs it before Minecraft's Vulkan instance and device exist: NGX names
 * the instance and device extensions DLSS-RR needs, and the mod's mixins add the supported ones to
 * Minecraft's lists. The same shim is used later for NGX init and RR.
 */
public final class VkNgxBoot {
    private static Ngx shim;
    private static String shimProblem;
    private static boolean tried;
    private static final List<String> addedInstance = new ArrayList<>();
    private static final List<String> missingInstance = new ArrayList<>();
    private static final List<String> addedDevice = new ArrayList<>();
    private static final List<String> missingDevice = new ArrayList<>();
    private static final List<String> missingFgInstance = new ArrayList<>();
    private static final List<String> missingFgDevice = new ArrayList<>();
    private static String fgSkipped;
    private static boolean deviceHookRan;
    private static String deviceSkipped;
    /** VK_NV_low_latency2 and VK_KHR_present_id, for Reflex with frame generation; optional. */
    public static final List<String> LOW_LATENCY_EXTENSIONS = List.of("VK_NV_low_latency2", "VK_KHR_present_id");
    private static boolean lowLatencyAdded;
    private static boolean presentIdFeature;
    private static String lowLatencyProblem = "the mixin that adds the device extensions did not run";

    private VkNgxBoot() {
    }

    /** The settings, loading the config first if the mod's entry point has not run yet. */
    public static RrSettings settings() {
        RrSettings s = RrRuntime.get().settings();
        if (s == null) {
            RrConfig.load();
            s = RrRuntime.get().settings();
        }
        return s;
    }

    /** The shim, loaded once from the configured folder; null with {@link #shimProblem()} set when it fails. */
    public static synchronized Ngx shim() {
        if (!tried) {
            tried = true;
            RrSettings s = settings();
            StringBuilder reason = new StringBuilder();
            shim = s == null ? null : Ngx.load(s.shimDir(), reason);
            if (shim == null) {
                shimProblem = s == null ? "no settings" : reason.toString();
                RrLog.warn("Vulkan backend: shim not loaded (" + shimProblem + "); DLSS-RR stays off");
            }
        }
        return shim;
    }

    public static synchronized String shimProblem() {
        return shimProblem;
    }

    /** NGX's instance extensions that the loader supports; the rest are recorded as missing. */
    public static synchronized List<String> instanceExtensions(Set<String> supported) {
        addedInstance.clear();
        missingInstance.clear();
        RrSettings s = settings();
        if (s == null || !s.enabled() || shim() == null) {
            return List.of();
        }
        try {
            for (String ext : shim.instanceExtensions()) {
                (supported.contains(ext) ? addedInstance : missingInstance).add(ext);
            }
        } catch (RuntimeException e) {
            RrLog.warn("Vulkan backend: NGX instance extension query failed: " + e.getMessage());
        }
        RrLog.info("Vulkan backend: NGX instance extensions added to Minecraft's instance: "
            + (addedInstance.isEmpty() ? "none" : String.join(", ", addedInstance))
            + (missingInstance.isEmpty() ? "" : "; not supported: " + String.join(", ", missingInstance)));
        missingFgInstance.clear();
        List<String> fg = fgExtensions(n -> n.instanceExtensions());
        for (String ext : fg) {
            if (!supported.contains(ext)) {
                missingFgInstance.add(ext);
            } else if (!addedInstance.contains(ext)) {
                addedInstance.add(ext);
            }
        }
        if (!fg.isEmpty()) {
            RrLog.info("Vulkan backend: frame generation instance extensions: " + String.join(", ", fg)
                + (missingFgInstance.isEmpty() ? "" : "; not supported: " + String.join(", ", missingFgInstance)));
        }
        return List.copyOf(addedInstance);
    }

    /** NGX's device extensions for this GPU that it supports; the rest are recorded as missing. */
    public static synchronized List<String> deviceExtensions(long instance, long physicalDevice, Set<String> supported) {
        deviceHookRan = true;
        deviceSkipped = null;
        addedDevice.clear();
        missingDevice.clear();
        RrSettings s = settings();
        lowLatencyAdded = false;
        if (s == null || !s.enabled()) {
            deviceSkipped = "the mod was disabled";
            lowLatencyProblem = "the mod was disabled when Minecraft created its Vulkan device; restart the game";
            return List.of();
        }
        if (shim() == null) {
            deviceSkipped = "the shim did not load: " + shimProblem;
            lowLatencyProblem = "the shim did not load";
            return List.of();
        }
        try {
            for (String ext : shim.deviceExtensions(instance, physicalDevice)) {
                (supported.contains(ext) ? addedDevice : missingDevice).add(ext);
            }
        } catch (RuntimeException e) {
            RrLog.warn("Vulkan backend: NGX device extension query failed: " + e.getMessage());
        }
        RrLog.info("Vulkan backend: NGX device extensions added to Minecraft's device: "
            + (addedDevice.isEmpty() ? "none" : String.join(", ", addedDevice))
            + (missingDevice.isEmpty() ? "" : "; not supported: " + String.join(", ", missingDevice)));
        // Frame generation's (DLSS-G's NGX list plus VK_KHR_swapchain). A missing one only keeps frame
        // generation off, never RR.
        missingFgDevice.clear();
        List<String> fg = fgExtensions(n -> n.deviceExtensions(instance, physicalDevice));
        for (String ext : fg) {
            if (!supported.contains(ext)) {
                missingFgDevice.add(ext);
            } else if (!addedDevice.contains(ext)) {
                addedDevice.add(ext);
            }
        }
        if (!fg.isEmpty()) {
            RrLog.info("Vulkan backend: frame generation device extensions: " + String.join(", ", fg)
                + (missingFgDevice.isEmpty() ? "" : "; not supported: " + String.join(", ", missingFgDevice)));
        }
        // Reflex (frame generation's low latency): both or neither. A missing one only leaves Reflex off.
        // Enabling them costs nothing until the shim turns the mode on for its swapchain.
        lowLatencyAdded = false;
        List<String> missingLowLatency = new ArrayList<>();
        for (String ext : LOW_LATENCY_EXTENSIONS) {
            if (!supported.contains(ext)) {
                missingLowLatency.add(ext);
            }
        }
        if (missingLowLatency.isEmpty()) {
            for (String ext : LOW_LATENCY_EXTENSIONS) {
                if (!addedDevice.contains(ext)) {
                    addedDevice.add(ext);
                }
            }
            lowLatencyAdded = true;
            lowLatencyProblem = null;
            RrLog.info("Vulkan backend: low latency (Reflex) device extensions added: "
                + String.join(", ", LOW_LATENCY_EXTENSIONS));
        } else {
            lowLatencyProblem = "the driver lacks " + String.join(", ", missingLowLatency);
            RrLog.info("Vulkan backend: no Reflex for frame generation: " + lowLatencyProblem);
        }
        return List.copyOf(addedDevice);
    }

    /** Why NGX cannot run on Minecraft's device as it was created, or null. */
    public static synchronized String deviceProblem() {
        if (!deviceHookRan) {
            return "the mixin that adds NGX's extensions to Minecraft's Vulkan device did not run "
                + "(see the mixin lines in latest.log)";
        }
        if (deviceSkipped != null) {
            return "NGX's extensions were not added to Minecraft's Vulkan device at start-up (" + deviceSkipped
                + "); restart the game";
        }
        if (!missingDevice.isEmpty()) {
            return "the GPU lacks NGX device extensions: " + String.join(", ", missingDevice);
        }
        return null;
    }

    /** The frame generation half of the shim's extension lists, or empty with {@link #fgProblem()} set. */
    private static List<String> fgExtensions(java.util.function.Function<FgNative, List<String>> query) {
        Ngx n = shim();
        if (n == null) {
            return List.of();
        }
        StringBuilder why = new StringBuilder();
        FgNative fg = FgNative.load(n.shimPath, why);
        if (fg == null) {
            fgSkipped = "the shim's frame generation half did not load: " + why;
            return List.of();
        }
        try {
            fgSkipped = null;
            return query.apply(fg);
        } catch (RuntimeException e) {
            fgSkipped = "the frame generation extension query failed: " + e.getMessage();
            RrLog.warn("Vulkan backend: " + fgSkipped);
            return List.of();
        }
    }

    /** Why frame generation cannot run on Minecraft's Vulkan instance and device as they were created, or null. */
    public static synchronized String fgProblem() {
        String rr = deviceProblem();
        if (rr != null) {
            return rr;
        }
        if (fgSkipped != null) {
            return fgSkipped;
        }
        // A missing instance extension is only logged: the list names the surface extensions of every window
        // system, and only the one in use matters; the shim names the missing one when it creates its surface.
        if (!missingFgDevice.isEmpty()) {
            return "the GPU lacks device extensions frame generation needs: " + String.join(", ", missingFgDevice);
        }
        return null;
    }

    /** Whether Minecraft's device was created with {@link #LOW_LATENCY_EXTENSIONS}. */
    public static synchronized boolean lowLatencyEnabled() {
        return lowLatencyAdded;
    }

    /** Whether the presentId feature was enabled on Minecraft's device (PHASERR_REFLEX_IDS=1 only). */
    public static synchronized boolean presentIdFeature() {
        return presentIdFeature;
    }

    public static synchronized void presentIdFeature(boolean enabled) {
        presentIdFeature = enabled;
    }

    /** Why the device has no low latency extensions, or null. */
    public static synchronized String lowLatencyProblem() {
        return lowLatencyProblem;
    }

    public static synchronized String describe() {
        return "instance +" + (addedInstance.isEmpty() ? "none" : String.join(", ", addedInstance))
            + "; device +" + (addedDevice.isEmpty() ? "none" : String.join(", ", addedDevice));
    }
}
