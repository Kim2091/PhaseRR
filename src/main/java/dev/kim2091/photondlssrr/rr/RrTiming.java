package dev.kim2091.photondlssrr.rr;

import java.util.Locale;

/** GPU times of the last N RR evaluations, in milliseconds. */
public final class RrTiming {
    private final float[] samples;
    private int next;
    private int count;
    private long total;

    public RrTiming(int capacity) {
        samples = new float[capacity];
    }

    public synchronized void add(float ms) {
        samples[next] = ms;
        next = (next + 1) % samples.length;
        count = Math.min(count + 1, samples.length);
        total++;
    }

    /** Evaluations measured since the feature was created. */
    public synchronized long total() {
        return total;
    }

    /** Returns {average, minimum, maximum, frames} over the window, or null before the first sample. */
    public synchronized float[] summary() {
        if (count == 0) {
            return null;
        }
        float sum = 0.0f;
        float min = Float.MAX_VALUE;
        float max = 0.0f;
        for (int i = 0; i < count; i++) {
            float v = samples[i];
            sum += v;
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        return new float[] {sum / count, min, max, count};
    }

    public String describe() {
        float[] s = summary();
        if (s == null) {
            return "no samples yet";
        }
        return String.format(Locale.ROOT, "avg %.3f ms, min %.3f, max %.3f over the last %d frames", s[0], s[1], s[2],
            (int) s[3]);
    }
}
