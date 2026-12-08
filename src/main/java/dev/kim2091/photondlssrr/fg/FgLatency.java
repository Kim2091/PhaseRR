package dev.kim2091.photondlssrr.fg;

import java.util.Locale;
import java.util.concurrent.locks.LockSupport;

import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.sdl.SDL_DisplayMode;

/**
 * Frame generation's low latency ({@link FgLowLatency}), one per backend runtime, render thread only.
 * <ul>
 * <li>NVIDIA Reflex (Vulkan backend, shim ABI 5, a device with VK_NV_low_latency2): the driver's sleep at the
 * start of each frame, before Minecraft reads input, and the frame's markers (simulation, render submit,
 * present: the hand-off to the present thread, as Streamline marks the game's own Present with frame
 * generation on). The sleep starts each frame just late enough that it does not queue behind the GPU.</li>
 * <li>Frame cap: with vsync on (FIFO) a fixed-refresh display shows one image per refresh, so real fps x
 * (generated + 1) above the refresh rate only fills the swapchain's queue (and then the present thread's),
 * which is pure latency. The cap keeps the real rate 1 % under refresh / (generated + 1): through Reflex's
 * minimum interval when Reflex runs, else by sleeping here.</li>
 * <li>Numbers: input to hand-off (measured here), hand-off to the real frame's present (the shim), and the
 * driver's own report when Reflex runs.</li>
 * </ul>
 */
final class FgLatency {
    /** The real rate is capped this far under refresh / (generated + 1). */
    private static final double CAP_MARGIN = 0.99;
    private static final long REFRESH_RECHECK_NANOS = 2_000_000_000L;
    private static final int SLEEP_TIMEOUT_MS = 100;

    private FgNative fg;
    private boolean reflex;
    private String reflexProblem = "frame generation is not running";
    private int appliedMode = -1;
    private int appliedIntervalUs = -1;
    private long frameId;
    private boolean frameMarked;
    private long inputNanos;
    private boolean inputOpen;
    private double inputToHandOffMs;
    private long capLastNanos;
    private int capIntervalUs;
    private float refreshHz;
    private long refreshWindow;
    private long refreshCheckedNanos;

    /** Frame generation started; reflex is whether the shim set low latency up, else problem says why not. */
    void attach(FgNative native_, boolean reflexOn, String problem) {
        fg = native_;
        reflex = reflexOn;
        reflexProblem = reflexOn ? null : problem;
        appliedMode = -1;
        appliedIntervalUs = -1;
        frameMarked = false;
        inputOpen = false;
        inputToHandOffMs = 0;
        capLastNanos = 0;
    }

    /** Frame generation stopped. */
    void detach() {
        FgReflexIds.set(0);
        fg = null;
        reflex = false;
        reflexProblem = "frame generation is not running";
        frameMarked = false;
        inputOpen = false;
        capIntervalUs = 0;
    }

    boolean reflexRunning() {
        return reflex && appliedMode > 0;
    }

    /**
     * The start of a frame, before Minecraft reads input: applies the setting, sleeps (Reflex or the frame
     * cap) and starts the frame's markers. capIntervalUs is {@link #capInterval}'s result.
     */
    void frameStart(FgLowLatency mode, int capIntervalUsNow) {
        frameMarked = false;
        FgReflexIds.set(0);
        if (fg == null) {
            return;
        }
        int wanted = mode.nativeMode;
        int interval = mode == FgLowLatency.OFF ? 0 : capIntervalUsNow;
        capIntervalUs = interval;
        if (reflex && (wanted != appliedMode || interval != appliedIntervalUs)) {
            if (fg.latencyMode(wanted, interval)) {
                appliedMode = wanted;
                appliedIntervalUs = interval;
            } else {
                // The shim lost its swapchain's low latency (or never had it): fall back to the plain cap.
                reflex = false;
                reflexProblem = fg.lastError();
                appliedMode = -1;
            }
        }
        if (reflex && wanted > 0) {
            fg.latencySleep(SLEEP_TIMEOUT_MS);
            frameId++;
            fg.latencyMarker(FgNative.MARKER_SIMULATION_START, frameId);
            fg.latencyMarker(FgNative.MARKER_INPUT_SAMPLE, frameId);
            frameMarked = true;
            FgReflexIds.set(frameId);
        } else if (interval > 0) {
            capSleep(interval * 1000L);
        }
        inputNanos = System.nanoTime();
        inputOpen = true;
    }

    /** One of FgNative's MARKER_ constants for the current frame; nothing when the frame is not marked. */
    void marker(int kind) {
        if (frameMarked && fg != null) {
            fg.latencyMarker(kind, frameId);
        }
    }

    /** The frame goes to the present thread now (fg_submit). Call {@link #handedOff()} right after. */
    void beforeHandOff() {
        marker(FgNative.MARKER_RENDERSUBMIT_END);
        marker(FgNative.MARKER_PRESENT_START);
    }

    void handedOff() {
        marker(FgNative.MARKER_PRESENT_END);
        FgReflexIds.set(0);
        if (inputOpen) {
            inputOpen = false;
            double ms = (System.nanoTime() - inputNanos) / 1.0e6;
            if (ms < 250) {
                inputToHandOffMs = inputToHandOffMs == 0 ? ms : inputToHandOffMs * 0.9 + ms * 0.1;
            }
        }
    }

    /**
     * The frame cap in microseconds for vsync (FIFO) on the window's display with generated frames per real
     * frame (0 when frames pass through), or 0 without vsync or a known refresh rate.
     */
    int capInterval(long sdlWindow, boolean vsync, int generated) {
        if (!vsync || sdlWindow == 0) {
            return 0;
        }
        long now = System.nanoTime();
        if (sdlWindow != refreshWindow || now - refreshCheckedNanos > REFRESH_RECHECK_NANOS) {
            refreshWindow = sdlWindow;
            refreshCheckedNanos = now;
            refreshHz = refreshRate(sdlWindow);
        }
        if (refreshHz < 20f) {
            return 0;
        }
        return (int) Math.ceil(1.0e6 * (Math.max(0, generated) + 1) / (refreshHz * CAP_MARGIN));
    }

    private static float refreshRate(long sdlWindow) {
        try {
            int display = SDLVideo.SDL_GetDisplayForWindow(sdlWindow);
            if (display == 0) {
                return 0f;
            }
            SDL_DisplayMode mode = SDLVideo.SDL_GetCurrentDisplayMode(display);
            return mode == null ? 0f : mode.refresh_rate();
        } catch (Throwable t) {
            return 0f;
        }
    }

    /** Sleeps until intervalNanos after the last frame start (CPU cap, without Reflex). */
    private void capSleep(long intervalNanos) {
        long now = System.nanoTime();
        long target = capLastNanos + intervalNanos;
        if (capLastNanos == 0 || now >= target || target - now > 250_000_000L) {
            capLastNanos = now;
            return;
        }
        long parkUntil = target - 1_000_000L;
        while ((now = System.nanoTime()) < parkUntil) {
            LockSupport.parkNanos(Math.min(parkUntil - now, 1_000_000L));
        }
        while (System.nanoTime() < target) {
            Thread.onSpinWait();
        }
        capLastNanos = target;
    }

    /**
     * The "Frame generation latency" status line. stats: the shim's fg_stats (index 13: hand-off to the
     * real frame's present); vsync: whether the swapchain waits for vblank.
     */
    String describe(FgLowLatency mode, double[] stats, boolean vsync) {
        StringBuilder sb = new StringBuilder();
        double toPresent = stats.length > 13 ? stats[13] : 0;
        if (inputToHandOffMs > 0 && toPresent > 0) {
            sb.append(String.format(Locale.ROOT, "input to present ~%.1f ms (input to hand-off %.1f, to the real "
                + "frame's present %.1f; display scan-out not included)", inputToHandOffMs + toPresent,
                inputToHandOffMs, toPresent));
        } else if (inputToHandOffMs > 0) {
            sb.append(String.format(Locale.ROOT, "input to hand-off %.1f ms (the shim reports no present time: "
                + "older shim)", inputToHandOffMs));
        } else {
            sb.append("no frames measured yet");
        }
        sb.append("; low latency ").append(mode.name().toLowerCase(Locale.ROOT)).append(": ");
        if (mode == FgLowLatency.OFF) {
            sb.append("off");
        } else if (reflexRunning()) {
            double[] l = fg.latencyStats();
            sb.append("Reflex ").append(l[1] >= 2 ? "on + boost" : l[1] >= 1 ? "on" : "requested, not applied");
            sb.append(String.format(Locale.ROOT, ", sleep %.1f ms", l[2]));
            if (l[3] > 0) {
                sb.append(String.format(Locale.ROOT, ", driver: game to render %.1f ms (input %.1f, simulation "
                    + "%.1f, submit %.1f, GPU %.1f) over %d frames", l[4], l[9], l[5], l[6], l[8], (long) l[3]));
            } else {
                sb.append(", no driver timings yet");
            }
        } else {
            sb.append("no Reflex (").append(reflexProblem == null ? "not applied" : reflexProblem).append(')');
        }
        if (mode != FgLowLatency.OFF) {
            if (capIntervalUs > 0) {
                sb.append(String.format(Locale.ROOT, ", real fps capped at %.1f (vsync at %.0f Hz)",
                    1.0e6 / capIntervalUs, refreshHz));
            } else {
                sb.append(vsync ? ", no cap (refresh rate unknown)" : ", no cap (vsync off)");
            }
        }
        return sb.toString();
    }

    /** One short line for F3: total latency and the mode. */
    String shortText(FgLowLatency mode, double[] stats) {
        double toPresent = stats.length > 13 ? stats[13] : 0;
        String latency = inputToHandOffMs > 0 && toPresent > 0
            ? String.format(Locale.ROOT, "~%.0f ms input to present", inputToHandOffMs + toPresent) : "latency n/a";
        String ll = mode == FgLowLatency.OFF ? "low latency off"
            : reflexRunning() ? (appliedMode >= 2 ? "Reflex + boost" : "Reflex")
            : capIntervalUs > 0 ? "frame cap" : "low latency idle";
        return latency + ", " + ll;
    }
}
