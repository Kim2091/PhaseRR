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
    /**
     * Largest distance, in blocks, the part's origin may have moved since the last frame and count as
     * motion rather than a teleport. It is the origin's displacement under D, not D's translation:
     * D's translation also holds the part's turn about the camera, which grows with the distance to
     * the camera (a mob 100 blocks away turning 30 degrees has a translation of about 50 blocks).
     */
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
     * D is valid only when the stored pose is from {@code currentFrame - 1}, M_now is invertible and D
     * moves the part's origin by less than {@link #MAX_TRANSLATION}. {@code (dx, dy, dz)} is camPrev - camNow; {@code scratch}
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
                // The part's origin this frame, and where D puts it.
                float ox = now.m30();
                float oy = now.m31();
                float oz = now.m32();
                float tx = delta.m00() * ox + delta.m10() * oy + delta.m20() * oz + delta.m30() - ox;
                float ty = delta.m01() * ox + delta.m11() * oy + delta.m21() * oz + delta.m31() - oy;
                float tz = delta.m02() * ox + delta.m12() * oy + delta.m22() * oz + delta.m32() - oz;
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
