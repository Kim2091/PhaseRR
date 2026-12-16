package dev.kim2091.photondlssrr.core;

import java.nio.file.Path;

/**
 * The settings the runtime reads; filled from the config file in game and from arguments in the harness.
 * dllDir holds nvngx_dlssd.dll, shimDir holds rr_shim.dll, logDir receives NGX's log files. hookPass is
 * the Iris composite pass RR runs before, guidePass the pass that must run earlier to write the guides.
 * specularHitDistance hands the pack's hit distance plane and the camera matrices to RR; flipClipY negates
 * the clip-space Y row of the view-to-clip matrix; transposeMatrices sends both matrices transposed.
 * entityMotion writes each entity part's last-frame position into Iris's ENTITY vertices for the pack.
 * fullWindowDepth resamples the pack's render-rectangle depth over the window after Iris's final pass.
 * preset is the RR render preset asked for at feature creation.
 * changeMask hands the pack's changed-surface mask (SSBO 9 plane 3) to RR as its bias-current-colour mask.
 */
public record RrSettings(boolean enabled, Path dllDir, Path shimDir, Path logDir, boolean vulkanValidation,
                         boolean ngxVerboseLog, boolean bypass, RrMode mode, RrPreset preset, String hookPass, String guidePass,
                         boolean invertJitterX, boolean invertJitterY, boolean specularHitDistance,
                         boolean flipClipY, boolean transposeMatrices, boolean entityMotion,
                         boolean fullWindowDepth, boolean changeMask) {
    public static final String DEFAULT_HOOK_PASS = "composite4";
    public static final String DEFAULT_GUIDE_PASS = "composite3_a";

    /** These settings with another RR preset. */
    public RrSettings withPreset(RrPreset p) {
        return new RrSettings(enabled, dllDir, shimDir, logDir, vulkanValidation, ngxVerboseLog, bypass, mode, p,
            hookPass, guidePass, invertJitterX, invertJitterY, specularHitDistance, flipClipY, transposeMatrices,
            entityMotion, fullWindowDepth, changeMask);
    }

    /** Settings for the tests only: RR on real frames keeps its defaults. */
    public static RrSettings forTests(Path dllDir, Path shimDir, Path logDir, boolean vulkanValidation) {
        return new RrSettings(true, dllDir, shimDir, logDir, vulkanValidation, false, false, RrMode.AUTO,
            RrPreset.DEFAULT, DEFAULT_HOOK_PASS, DEFAULT_GUIDE_PASS, false, false, true, true, false, true, true,
            true);
    }
}
