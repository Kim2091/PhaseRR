package dev.kim2091.photondlssrr.fg;

import java.util.function.Consumer;

/**
 * Tells the player once, in game, why frame generation is on in the config but not running. The reason is
 * always on the status line in Mod Menu too; this is for the player who turned it on and saw nothing
 * happen. A failure is shown at once; a "waiting" state only after it has lasted WAIT_NOTICE_NANOS of game
 * frames (so the normal wait for the first DLSS-RR frame says nothing). Each reason is shown once until the
 * config is saved again or frame generation runs. The sink (FgHooks: a toast and a chat line) is set by the
 * mod; without one (the harness) nothing is shown.
 */
public final class FgNotice {
    private static final long WAIT_NOTICE_NANOS = 15_000_000_000L;

    private static volatile Consumer<String> sink;
    private static String shown;
    private static String pending;
    private static String waitingReason;
    private static long waitingSince;

    private FgNotice() {
    }

    public static void setSink(Consumer<String> s) {
        sink = s;
    }

    /** Frame generation failed or cannot start for this reason. */
    public static synchronized void problem(String reason) {
        waitingReason = null;
        if (!reason.equals(shown)) {
            pending = reason;
        }
    }

    /** Frame generation waits for this; shown only if it lasts. */
    public static synchronized void waiting(String reason) {
        if (!reason.equals(waitingReason)) {
            waitingReason = reason;
            waitingSince = 0;
        }
    }

    /** Frame generation runs: nothing to tell, and a later problem is new again. */
    public static synchronized void running() {
        waitingReason = null;
        pending = null;
        shown = null;
    }

    /** The config was saved: the same problem may be shown again. */
    public static synchronized void reset() {
        waitingReason = null;
        pending = null;
        shown = null;
    }

    /**
     * Called once a frame on the render thread. inGame: a level is shown, so the player can read a message;
     * the wait for DLSS-RR only counts then.
     */
    public static void frame(boolean inGame) {
        String show = null;
        synchronized (FgNotice.class) {
            if (!inGame) {
                return;
            }
            long now = System.nanoTime();
            if (waitingReason != null) {
                if (waitingSince == 0) {
                    waitingSince = now;
                } else if (now - waitingSince > WAIT_NOTICE_NANOS && !waitingReason.equals(shown)) {
                    pending = waitingReason;
                }
            }
            if (pending != null) {
                show = pending;
                shown = pending;
                pending = null;
            }
        }
        Consumer<String> s = sink;
        if (show != null && s != null) {
            s.accept(show);
        }
    }
}
