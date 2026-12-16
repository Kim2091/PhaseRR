package dev.kim2091.photondlssrr;

import dev.kim2091.photondlssrr.config.RrConfig;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgDebugEntry;
import dev.kim2091.photondlssrr.fg.FgHooks;
import dev.kim2091.photondlssrr.iris.IrisPresence;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PhaseRr implements ClientModInitializer {
    public static final String MOD_ID = "phaserr";
    private static final Logger LOGGER = LoggerFactory.getLogger("PhaseRR");
    /** NVIDIA's attribution in the start-up log line; the About tab has the same text. */
    public static final String NVIDIA_ATTRIBUTION =
        "DLSS and Ray Reconstruction by NVIDIA. Uses the NVIDIA DLSS / NGX SDK.";

    /** The mod's version from its fabric.mod.json. */
    public static String version() {
        return FabricLoader.getInstance().getModContainer(MOD_ID)
            .map(c -> c.getMetadata().getVersion().getFriendlyString())
            .orElse("unknown");
    }

    @Override
    public void onInitializeClient() {
        RrLog.setSink((level, message) -> {
            switch (level) {
                case INFO -> LOGGER.info(message);
                case WARN -> LOGGER.warn(message);
                case ERROR -> LOGGER.error(message);
            }
        });
        try {
            RrConfig.load();
            FgHooks.installNoticeSink();
            FgDebugEntry.register();
            RrLog.info("PhaseRR " + version() + " loaded. " + NVIDIA_ATTRIBUTION
                + " Mod licence Apache-2.0; rr_shim.dll is under NVIDIA's binary terms. Config " + RrConfig.file()
                + ", DLL folder " + RrConfig.get().resolvedDllDir()
                + ". The probe runs on the first OpenGL frame.");
            if (IrisPresence.LOADED) {
                String version = IrisPresence.version();
                String builtFor = IrisPresence.builtFor();
                RrStatus.set("Iris", version + (IrisPresence.IRIS_1_12 ? " (1.12 build: RR runs in Minecraft's device "
                    + "on the Vulkan backend and through the OpenGL interop on the OpenGL backend)" : "")
                    + (version != null && version.startsWith(builtFor)
                    ? "" : " (WARNING: built for " + builtFor + "; RR turns itself off if the layout differs)"));
            } else {
                RrStatus.set("Iris", "not loaded; RR on real frames needs Iris");
            }
            if (Boolean.getBoolean("photondlssrr.autotest")) {
                RrRuntime.get().request(RrRuntime.Action.INTEROP_SELF_TEST);
                RrRuntime.get().request(RrRuntime.Action.RR_TEST_FRAME);
            }
        } catch (Throwable t) {
            RrLog.error("Initialisation failed; the mod stays off", t);
        }
    }
}
