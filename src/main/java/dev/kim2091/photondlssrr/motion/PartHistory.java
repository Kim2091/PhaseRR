package dev.kim2091.photondlssrr.motion;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * The pose matrix one model part or item submit had in the frame it was last drawn. {@link #update} turns
 * it into the delta matrix D = T(camPrev - camNow) * M_prev * inverse(M_now), which maps a vertex's
 * position in this frame's buffer to the position the same vertex had in the previous frame, expressed in
 * this frame's camera-relative space.
 */
public final class PartHistory {
    /** Largest translation of D, in blocks, that counts as motion rather than a teleport. */
    static final float MAX_TRANSLATION = 16.0f;
    /** Smallest absolute determinant of M_now that is inverted. */
    static final float MIN_DETERMINANT = 1.0e-12f;

    private final Matrix4f pose = new Matrix4f();
    private int frame = Integer.MIN_VALUE;

    public int frame() {
        return frame;
    }

    /**
     * Stores {@code now} as the pose of {@code currentFrame} and returns whether {@code delta} now holds D.
     * D is valid only when the stored pose is from {@code currentFrame - 1}, M_now is invertible and D's
     * translation is under {@link #MAX_TRANSLATION}. {@code (dx, dy, dz)} is camPrev - camNow; {@code scratch}
     * is overwritten.
     */
    public boolean update(int currentFrame, Matrix4fc now, float dx, float dy, float dz, Matrix4f delta,
                          Matrix4f scratch) {
        boolean valid = false;
        if (frame == currentFrame - 1) {
            float det = now.determinant();
            if (Math.abs(det) > MIN_DETERMINANT) {
                scratch.set(now).invert();
                delta.set(pose).mul(scratch).translateLocal(dx, dy, dz);
                float tx = delta.m30();
                float ty = delta.m31();
                float tz = delta.m32();
                valid = tx * tx + ty * ty + tz * tz < MAX_TRANSLATION * MAX_TRANSLATION;
            }
        }
        pose.set(now);
        frame = currentFrame;
        return valid;
    }

    /** Forgets the stored pose, for reuse from a pool. */
    public void clear() {
        frame = Integer.MIN_VALUE;
    }
}
