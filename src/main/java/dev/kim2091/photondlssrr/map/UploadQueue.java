package dev.kim2091.photondlssrr.map;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A per-frame budget for texture updates, fair across keys. Each frame allows {@code budget} updates.
 * Keys turned away wait in arrival order; at the start of each frame the oldest waiters asked for last
 * frame get the frame's slots first, so every key that keeps asking is served within a bounded number of
 * frames. First updates of a key may go over the budget by up to {@code extraFirsts} a frame.
 * Not thread-safe; it is used on the render thread.
 */
public final class UploadQueue<K> {
    /** Frames a waiter may go unasked before it leaves the queue. */
    static final int STALE_FRAMES = 120;

    private final LinkedHashMap<K, Long> waiting = new LinkedHashMap<>();
    private final Set<K> granted = new HashSet<>();
    private long frame;
    private int budget;
    private int extraFirsts;
    private int free;
    private int firstsOver;
    private int admitted;
    private int deferred;

    /**
     * Starts a frame with the given budget. A budget of 0 or less admits every update.
     * Reserves this frame's slots for the oldest waiters that asked last frame.
     */
    public void beginFrame(int budget, int extraFirsts) {
        frame++;
        this.budget = budget;
        this.extraFirsts = Math.max(0, extraFirsts);
        granted.clear();
        firstsOver = 0;
        admitted = 0;
        deferred = 0;
        if (budget <= 0) {
            waiting.clear();
            free = 0;
            return;
        }
        Iterator<Map.Entry<K, Long>> it = waiting.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<K, Long> e = it.next();
            long seen = e.getValue();
            if (seen < frame - STALE_FRAMES) {
                it.remove();
            } else if (seen == frame - 1 && granted.size() < budget) {
                granted.add(e.getKey());
            }
        }
        free = budget - granted.size();
    }

    /**
     * Whether {@code key} may update now. {@code first} marks a key that has never updated; with
     * {@code mayDeferFirst} false such a key is always admitted. A key turned away keeps its place in
     * the queue and should ask again on a later frame.
     */
    public boolean admit(K key, boolean first, boolean mayDeferFirst) {
        if (budget <= 0) {
            admitted++;
            return true;
        }
        if (granted.remove(key) || takeFree()) {
            waiting.remove(key);
            admitted++;
            return true;
        }
        if (first && (!mayDeferFirst || firstsOver < extraFirsts)) {
            firstsOver++;
            waiting.remove(key);
            admitted++;
            return true;
        }
        waiting.put(key, frame);
        deferred++;
        return false;
    }

    private boolean takeFree() {
        if (free > 0) {
            free--;
            return true;
        }
        return false;
    }

    /** Updates admitted since the frame began. */
    public int admitted() {
        return admitted;
    }

    /** Updates turned away since the frame began. */
    public int deferred() {
        return deferred;
    }

    /** Keys waiting for a slot. */
    public int waiting() {
        return waiting.size();
    }

    /** True while {@code key} waits for a slot. */
    public boolean isWaiting(K key) {
        return waiting.containsKey(key);
    }

    public void clear() {
        waiting.clear();
        granted.clear();
        free = 0;
        admitted = 0;
        deferred = 0;
    }
}
