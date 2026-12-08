package dev.kim2091.photondlssrr.fg;

/**
 * Frame generation settings. windowMode is fg_window_mode (0 automatic, 1 child window, 2 game window).
 * uiRecomposition hands DLSS-G the HUD-less colour and a UI image; invertMotionX/Y negate the motion
 * vectors DLSS-G gets after they are turned upright; flipClipY negates the clip-space Y of its matrices;
 * sendJitter hands DLSS-G the pack's jitter in render pixels, else zero; debug holds the debug options;
 * lowLatency is the low latency setting (Reflex and the vsync frame cap).
 */
public record FgSettings(FgMode mode, int windowMode, boolean uiRecomposition, boolean invertMotionX,
                         boolean invertMotionY, boolean flipClipY, boolean sendJitter, FgDebug debug,
                         FgLowLatency lowLatency) {
    public static final FgSettings OFF = new FgSettings(FgMode.OFF, 0, true, false, false, false, true);

    /** With the default low latency setting (on). */
    public FgSettings(FgMode mode, int windowMode, boolean uiRecomposition, boolean invertMotionX,
                      boolean invertMotionY, boolean flipClipY, boolean sendJitter, FgDebug debug) {
        this(mode, windowMode, uiRecomposition, invertMotionX, invertMotionY, flipClipY, sendJitter, debug,
            FgLowLatency.ON);
    }

    /** Without debug options. */
    public FgSettings(FgMode mode, int windowMode, boolean uiRecomposition, boolean invertMotionX,
                      boolean invertMotionY, boolean flipClipY, boolean sendJitter) {
        this(mode, windowMode, uiRecomposition, invertMotionX, invertMotionY, flipClipY, sendJitter, FgDebug.NONE);
    }
}
