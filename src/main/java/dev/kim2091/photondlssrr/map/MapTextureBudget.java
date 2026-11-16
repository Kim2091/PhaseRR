package dev.kim2091.photondlssrr.map;

import dev.kim2091.photondlssrr.core.RrLog;

/**
 * Limits how many map textures update per frame and makes each update cheaper. A map whose texture is
 * due for an update converts its 16384 colours and uploads them when it is next drawn. Every map data
 * packet marks its map due, also one that resends the same colours, so batches of a few hundred maps made
 * 25-50 ms frames. With the budget on:
 * <ul>
 * <li>an update whose colours equal the last uploaded ones ends at once, outside the budget;</li>
 * <li>at most {@code perFrame} maps update per frame, fairly in turn; a map over budget keeps showing its
 * last texture and updates on a later frame;</li>
 * <li>a map that has never uploaded always uploads when drawn outside item frames; in item frames up to
 * {@link #EXTRA_FIRSTS_PER_BUDGET} times the budget of them may go over it per frame, and the rest are not
 * drawn until their turn, so no frame shows an unwritten texture;</li>
 * <li>the colours go through a lookup table; the pixels are the ones vanilla writes.</li>
 * </ul>
 * Every 10 seconds with map updates, the log gets one line of counts. Used on the render thread.
 */
public final class MapTextureBudget {
    /** First uploads in item frames that may go over the budget per frame, per map of budget. */
    public static final int EXTRA_FIRSTS_PER_BUDGET = 3;
    public static final int DEFAULT_PER_FRAME = 16;
    public static final int MAX_PER_FRAME = 1024;

    private static final long LOG_INTERVAL_NS = 10_000_000_000L;
    private static final UploadQueue<Object> QUEUE = new UploadQueue<>();
    private static volatile boolean enabled = true;
    private static volatile int perFrame = DEFAULT_PER_FRAME;
    private static int itemFrameDepth;
    private static boolean hideCurrent;
    private static long windowStart = System.nanoTime();
    private static int unchanged;
    private static int updated;
    private static int deferred;
    private static int hidden;
    private static int worstFrame;

    private MapTextureBudget() {
    }

    public static void configure(boolean on, int mapsPerFrame) {
        enabled = on;
        perFrame = Math.max(0, Math.min(MAX_PER_FRAME, mapsPerFrame));
    }

    public static boolean active() {
        return enabled;
    }

    /** Starts the budget of a new frame and logs the counts every 10 seconds. */
    public static void beginFrame() {
        updated += QUEUE.admitted();
        deferred += QUEUE.deferred();
        worstFrame = Math.max(worstFrame, QUEUE.admitted());
        long now = System.nanoTime();
        if (now - windowStart >= LOG_INTERVAL_NS) {
            if (unchanged + updated + deferred > 0) {
                RrLog.info("Map textures in the last " + (now - windowStart) / 1_000_000_000L + " s: " + updated
                    + " updated (at most " + worstFrame + " in a frame), " + unchanged
                    + " due with unchanged colours (skipped), " + deferred + " held to a later frame, " + hidden
                    + " first uploads not drawn yet, " + QUEUE.waiting() + " waiting");
            }
            windowStart = now;
            unchanged = 0;
            updated = 0;
            deferred = 0;
            hidden = 0;
            worstFrame = 0;
        }
        if (!enabled) {
            QUEUE.clear();
            return;
        }
        int n = perFrame;
        QUEUE.beginFrame(n, n * EXTRA_FIRSTS_PER_BUDGET);
    }

    /**
     * Whether a map due for an update may update now. {@code first} marks a map that has never uploaded.
     * A first upload turned away inside an item frame marks the frame's map as not drawn.
     */
    public static boolean admit(Object map, boolean first) {
        boolean inFrame = itemFrameDepth > 0;
        boolean ok = QUEUE.admit(map, first, inFrame);
        if (!ok && first) {
            hideCurrent = true;
            hidden++;
        }
        return ok;
    }

    /** Counts an update that ended because its colours equal the last upload. */
    public static void countUnchanged() {
        unchanged++;
    }

    /** Opens the scope of an item frame preparing its map. */
    public static void enterItemFrame() {
        itemFrameDepth++;
        hideCurrent = false;
    }

    /** Closes the scope; true when the map's texture has never uploaded and must not be drawn this frame. */
    public static boolean exitItemFrame() {
        itemFrameDepth = Math.max(0, itemFrameDepth - 1);
        boolean hide = hideCurrent;
        hideCurrent = false;
        return hide;
    }

    public static String describe() {
        if (!enabled) {
            return "off (config): maps update as in vanilla";
        }
        String budget = perFrame == 0 ? "no per-frame limit"
            : "at most " + perFrame + " map texture updates per frame, in turn (first uploads in item frames "
                + "up to " + perFrame * (1 + EXTRA_FIRSTS_PER_BUDGET) + ")";
        return "on: updates with unchanged colours are skipped; " + budget + "; table colour conversion";
    }
}
