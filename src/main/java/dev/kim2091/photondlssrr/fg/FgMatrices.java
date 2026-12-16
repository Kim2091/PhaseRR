package dev.kim2091.photondlssrr.fg;

import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.RrMatrices;

import org.joml.Matrix4d;

/**
 * DLSS-G's camera data for one frame. Matrices are built for column vectors in double precision and
 * written in OpenGL's column-major order, which is the row-major storage for row vectors that NGX reads.
 * View space is relative to a world anchor near the camera; clip depth is mapped to [0, 1], matching the
 * depth the guide pass writes.
 */
final class FgMatrices {
    private FgMatrices() {
    }

    /** View-to-clip with depth in [0, 1], and Y negated when flipY is set. */
    static Matrix4d viewToClip(float[] projection, boolean flipY) {
        Matrix4d p = new Matrix4d().set(toDouble(projection));
        Matrix4d remap = new Matrix4d().m22(0.5).m32(0.5);
        if (flipY) {
            remap.m11(-1.0);
        }
        return remap.mul(p);
    }

    static Matrix4d worldToView(CameraView v, double[] anchor) {
        return new Matrix4d().set(toDouble(RrMatrices.worldToView(v.modelView(), anchor[0], anchor[1], anchor[2],
            v.x(), v.y(), v.z())));
    }

    /** Fills the camera fields of f from the current and previous camera. */
    static void fill(FgNative.Frame f, CameraView cur, CameraView prev, double[] anchor, boolean flipY) {
        Matrix4d proj = viewToClip(cur.projection(), flipY);
        Matrix4d view = worldToView(cur, anchor);
        Matrix4d prevProj = viewToClip(prev.projection(), flipY);
        Matrix4d prevView = worldToView(prev, anchor);
        Matrix4d viewProj = new Matrix4d(proj).mul(view);
        Matrix4d prevViewProj = new Matrix4d(prevProj).mul(prevView);
        Matrix4d clipToPrev = new Matrix4d(prevViewProj).mul(new Matrix4d(viewProj).invert());
        Matrix4d prevToClip = new Matrix4d(clipToPrev).invert();

        put(proj, f.viewToClip);
        put(new Matrix4d(proj).invert(), f.clipToView);
        put(clipToPrev, f.clipToPrevClip);
        put(prevToClip, f.prevClipToClip);

        // The rows of the view rotation are the camera axes in world space; the camera looks down -Z.
        f.right[0] = (float) view.m00();
        f.right[1] = (float) view.m10();
        f.right[2] = (float) view.m20();
        f.up[0] = (float) view.m01();
        f.up[1] = (float) view.m11();
        f.up[2] = (float) view.m21();
        f.fwd[0] = (float) -view.m02();
        f.fwd[1] = (float) -view.m12();
        f.fwd[2] = (float) -view.m22();
        f.pos[0] = (float) (cur.x() - anchor[0]);
        f.pos[1] = (float) (cur.y() - anchor[1]);
        f.pos[2] = (float) (cur.z() - anchor[2]);

        float[] p = cur.projection();
        f.near = p[14] / (p[10] - 1.0f);
        f.far = p[14] / (p[10] + 1.0f);
        f.fov = (float) (2.0 * Math.atan(1.0 / p[5]));
        f.aspect = p[5] / p[0];
    }

    /**
     * Fills the motion scale and the jitter of f, for the OpenGL and the Vulkan path alike. jitterX, jitterY
     * are the pack's jitter in render pixels as RR gets it, in the guide buffer's bottom-up rows; the motion
     * image is motionWidth x motionHeight, upright, in pixels.
     */
    static void fillMotion(FgNative.Frame f, FgSettings s, int motionWidth, int motionHeight, float jitterX,
                           float jitterY) {
        // RR's images keep the buffer's rows; DLSS-G's are upright, so the jitter's Y is negated, like the
        // motion's.
        f.jitterX = s.sendJitter() ? jitterX : 0.0f;
        f.jitterY = s.sendJitter() ? -jitterY : 0.0f;
        // The motion image holds pixels of its own resolution, the unit DLSS-G expects after the scale
        // (DLSS-FG guide, "Motion Vectors (pMVecs)" and DLSSG.MvecScaleX/Y), so the scale is 1.
        boolean normalized = s.debug().normalizedMotionScale();
        f.mvecScaleX = normalized ? 1.0f / motionWidth : 1.0f;
        f.mvecScaleY = normalized ? 1.0f / motionHeight : 1.0f;
    }

    private static void put(Matrix4d m, float[] out) {
        double[] d = m.get(new double[16]);
        for (int i = 0; i < 16; i++) {
            out[i] = (float) d[i];
        }
    }

    private static double[] toDouble(float[] m) {
        double[] d = new double[16];
        for (int i = 0; i < 16; i++) {
            d[i] = m[i];
        }
        return d;
    }
}
