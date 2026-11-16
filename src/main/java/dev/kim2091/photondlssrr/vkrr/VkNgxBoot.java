package dev.kim2091.photondlssrr.vkrr;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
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
    private static boolean deviceHookRan;
    private static String deviceSkipped;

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
        return List.copyOf(addedInstance);
    }

    /** NGX's device extensions for this GPU that it supports; the rest are recorded as missing. */
    public static synchronized List<String> deviceExtensions(long instance, long physicalDevice, Set<String> supported) {
        deviceHookRan = true;
        deviceSkipped = null;
        addedDevice.clear();
        missingDevice.clear();
        RrSettings s = settings();
        if (s == null || !s.enabled()) {
            deviceSkipped = "the mod was disabled";
            return List.of();
        }
        if (shim() == null) {
            deviceSkipped = "the shim did not load: " + shimProblem;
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

    public static synchronized String describe() {
        return "instance +" + (addedInstance.isEmpty() ? "none" : String.join(", ", addedInstance))
            + "; device +" + (addedDevice.isEmpty() ? "none" : String.join(", ", addedDevice));
    }
}
