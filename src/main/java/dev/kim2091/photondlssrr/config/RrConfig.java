package dev.kim2091.photondlssrr.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import dev.kim2091.photondlssrr.core.Platform;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrMode;
import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgDebug;
import dev.kim2091.photondlssrr.fg.FgLowLatency;
import dev.kim2091.photondlssrr.fg.FgMode;
import dev.kim2091.photondlssrr.fg.FgRuntime;
import dev.kim2091.photondlssrr.fg.FgSettings;
import dev.kim2091.photondlssrr.install.BundledShim;
import dev.kim2091.photondlssrr.iris.ShadowMapFrames;
import dev.kim2091.photondlssrr.iris.WindowDepth;
import dev.kim2091.photondlssrr.map.MapTextureBudget;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import net.fabricmc.loader.api.FabricLoader;

/**
 * The mod's settings, stored as JSON in config/phaserr.json and applied live. The first start after the
 * rename copies them and the DLL folder from the former name's config/photon-dlss-rr.json and
 * config/photon-dlss-rr ({@link ConfigMigration}).
 */
public final class RrConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static RrConfig current = new RrConfig();

    public boolean enabled = true;
    /**
     * Folder holding nvngx_dlssd.dll (libnvidia-ngx-dlssd.so.* on Linux); empty means config/phaserr. The
     * shim is taken from the same folder when it is there, else from config/phaserr. A Windows path is
     * ignored on Linux.
     */
    public String dllDir = "";
    /**
     * On: the shim bundled in the jar is copied into config/phaserr when it is missing there or differs. Off:
     * a shim already in config/phaserr is kept as it is (for your own builds).
     */
    public boolean useBundledShim = true;
    /** Whether the NVIDIA download screen was shown once at start; Mod Menu still offers it. */
    public boolean dlssDownloadOffered = false;
    public boolean vulkanValidation = false;
    public boolean ngxVerboseLog = false;
    public int overlaySeconds = 20;
    /** Skips RR and the handshake, so the pack shows its own fallback. */
    public boolean bypass = false;
    /** RrMode name; AUTO follows the pack's DLSS_RR_MODE. */
    public String rrMode = RrMode.AUTO.name();
    /** RrPreset name; DEFAULT lets NGX pick. An unknown name reads as DEFAULT. */
    public String rrPreset = RrPreset.DEFAULT.name();
    public String hookPass = RrSettings.DEFAULT_HOOK_PASS;
    public String guidePass = RrSettings.DEFAULT_GUIDE_PASS;
    public boolean invertJitterX = false;
    public boolean invertJitterY = false;
    /** Hands the pack's specular hit distance and the camera matrices to RR when the pack provides them. */
    public boolean specularHitDistance = true;
    /** Writes each entity part's last-frame position into the vertices for the pack's motion vectors. */
    public boolean entityMotion = true;
    /** Resamples the pack's render-rectangle depth over the window after Iris's final pass. */
    public boolean fullWindowDepth = true;
    /** Hands the pack's changed-surface mask to RR, which drops its history where a surface is new. */
    public boolean changeMask = true;
    /** Keeps the static terrain cells of a pack that asks for them in its mod voxel image (ptpack MOD-VOXELS.md). */
    public boolean modVoxels = true;
    /** CPU time per frame, in milliseconds, the voxel upload may spend encoding sections. */
    public float voxelBudgetMs = 2.0f;
    /** Skips the map work of item frames in Iris's shadow pass, where maps are never drawn. */
    public boolean shadowMapFrames = true;
    /** Limits and cheapens map texture updates per frame. */
    public boolean mapTextureBudget = true;
    /** Map texture updates allowed per frame; 0 allows every update. */
    public int mapUpdatesPerFrame = MapTextureBudget.DEFAULT_PER_FRAME;
    public boolean flipClipY = true;
    public boolean transposeMatrices = false;
    /** DLSS Frame Generation, stored as its own section. */
    public FrameGeneration frameGeneration = new FrameGeneration();

    /** The "frameGeneration" section of the config file. */
    public static final class FrameGeneration {
        /** FgMode name. */
        public String mode = FgMode.OFF.name();
        /** fg_window_mode: 0 automatic, 1 child window, 2 game window. */
        public int swapchainWindow = 0;
        public boolean uiRecomposition = true;
        public boolean invertMotionX = false;
        public boolean invertMotionY = false;
        public boolean flipClipY = false;
        public boolean sendJitter = true;
        /** Debug: mvecScale = 1 / motion size, as 0.9.0 sent it, instead of 1. */
        public boolean normalizedMotionScale = false;
        /** Debug: FgDebug.View name, the input shown in place of the frame. */
        public String debugView = FgDebug.View.OFF.name();
        /** Debug: compare the motion image with the camera matrices once a second. */
        public boolean checkInputs = false;
        /** FgLowLatency name: Reflex (Vulkan backend) and the vsync frame cap. */
        public String lowLatency = FgLowLatency.ON.name();
    }

    public static RrConfig get() {
        return current;
    }

    public static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("phaserr.json");
    }

    public static Path defaultDllDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("phaserr");
    }

    public Path resolvedDllDir() {
        if (dllDir == null || dllDir.isBlank()) {
            return defaultDllDir();
        }
        String dir = dllDir.trim();
        if (!Platform.WINDOWS && Platform.looksLikeWindowsPath(dir)) {
            // A config copied from a Windows install; the path means nothing here.
            return defaultDllDir();
        }
        return Path.of(dir);
    }

    public static void load() {
        Path f = file();
        Path configDir = FabricLoader.getInstance().getConfigDir();
        ConfigMigration.Result migration = ConfigMigration.run(configDir, f, defaultDllDir());
        if (Files.isRegularFile(f)) {
            try {
                RrConfig loaded = GSON.fromJson(Files.readString(f, StandardCharsets.UTF_8), RrConfig.class);
                if (loaded != null) {
                    if (loaded.frameGeneration == null) {
                        loaded.frameGeneration = new FrameGeneration();
                    }
                    current = loaded;
                    if (!Platform.WINDOWS && current.dllDir != null
                        && Platform.looksLikeWindowsPath(current.dllDir.trim())) {
                        RrLog.warn("DLL folder setting " + current.dllDir + " is a Windows path; using "
                            + defaultDllDir() + " instead. Clear the setting or point it at a folder here.");
                    }
                }
                if (migration.dirCopied()) {
                    String moved = ConfigMigration.migratedDllDir(current.dllDir,
                        configDir.resolve(ConfigMigration.OLD_DIR), defaultDllDir());
                    if (moved != null) {
                        RrLog.info("DLL folder setting " + current.dllDir + " now points at the copy in " + moved);
                        current.dllDir = moved;
                    }
                }
            } catch (Exception e) {
                RrLog.warn("Could not read " + f + ", using defaults: " + e);
            }
        }
        try {
            Files.createDirectories(defaultDllDir());
        } catch (IOException e) {
            RrLog.warn("Could not create " + defaultDllDir() + ": " + e);
        }
        installBundledShim();
        save();
        apply();
    }

    /** Copies the shim of this jar into config/phaserr, unless the player keeps their own (BundledShim). */
    private static void installBundledShim() {
        Path own = current.resolvedDllDir();
        BundledShim.ensure(BundledShim.jar(), Ngx.SHIM_NAME, defaultDllDir(),
            own.toAbsolutePath().normalize().equals(defaultDllDir().toAbsolutePath().normalize()) ? null : own,
            current.useBundledShim);
    }

    public static void save() {
        try {
            Files.writeString(file(), GSON.toJson(current), StandardCharsets.UTF_8);
        } catch (IOException e) {
            RrLog.warn("Could not write " + file() + ": " + e);
        }
    }

    public static void apply() {
        RrConfig c = current;
        Path dir = c.resolvedDllDir();
        Path shimDir = Files.isRegularFile(dir.resolve(Ngx.SHIM_NAME)) ? dir : defaultDllDir();
        String hook = c.hookPass == null || c.hookPass.isBlank() ? RrSettings.DEFAULT_HOOK_PASS : c.hookPass.trim();
        String guide = c.guidePass == null || c.guidePass.isBlank() ? RrSettings.DEFAULT_GUIDE_PASS : c.guidePass.trim();
        WindowDepth.retry();
        ShadowMapFrames.setEnabled(c.shadowMapFrames);
        RrStatus.setIfChanged("Shadow map frames", ShadowMapFrames.describe());
        MapTextureBudget.configure(c.mapTextureBudget, c.mapUpdatesPerFrame);
        RrStatus.setIfChanged("Map texture budget", MapTextureBudget.describe());
        RrRuntime.get().configure(new RrSettings(c.enabled, dir, shimDir, defaultDllDir().resolve("ngx-logs"),
            c.vulkanValidation, c.ngxVerboseLog, c.bypass, RrMode.parse(c.rrMode), RrPreset.parse(c.rrPreset), hook,
            guide, c.invertJitterX, c.invertJitterY, c.specularHitDistance, c.flipClipY, c.transposeMatrices,
            c.entityMotion, c.fullWindowDepth, c.changeMask),
            c.overlaySeconds);
        FrameGeneration fgc = c.frameGeneration == null ? new FrameGeneration() : c.frameGeneration;
        FgRuntime.get().configure(new FgSettings(FgMode.parse(fgc.mode), Math.max(0, Math.min(2, fgc.swapchainWindow)),
            fgc.uiRecomposition, fgc.invertMotionX, fgc.invertMotionY, fgc.flipClipY, fgc.sendJitter,
            new FgDebug(fgc.normalizedMotionScale, FgDebug.View.parse(fgc.debugView), fgc.checkInputs),
            FgLowLatency.parse(fgc.lowLatency)));
    }
}
