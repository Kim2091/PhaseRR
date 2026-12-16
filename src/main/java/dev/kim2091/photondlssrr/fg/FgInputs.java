package dev.kim2091.photondlssrr.fg;

import dev.kim2091.photondlssrr.rr.CameraView;

import java.util.Arrays;
import java.util.Locale;

/**
 * The conventions of DLSS-G's inputs in one place, as plain arithmetic, so the runtime check and the
 * offline check use the same code. Images are upright: texel (x, y) has y counted from the top row. Clip
 * space has +Y up and depth in [0, 1] (0 at the near plane). Matrices are float[16] in row-major order
 * for row vectors, v' = v * M. Motion is in pixels of the motion image, from a texel's position in this
 * frame to its position in the previous frame, +Y down.
 */
public final class FgInputs {
    private FgInputs() {
    }

    /** The clip-to-previous-clip matrix DLSS-G gets for the two cameras. */
    public static float[] clipToPrevClip(CameraView current, CameraView previous, double[] anchor) {
        FgNative.Frame f = new FgNative.Frame();
        FgMatrices.fill(f, current, previous, anchor, false);
        return f.clipToPrevClip.clone();
    }

    /**
     * The depth the guide pass writes for a linear view depth: the window depth of the column-major GL
     * projection, mapped to [0, 1]; 1 for the sky. Mirrors the GUIDES shader in {@link FgGl}.
     */
    public static float hardwareDepth(float[] projection, float linear) {
        if (!(linear > 0.0f && linear < 65000.0f)) {
            return 1.0f;
        }
        float d = 0.5f * (projection[14] - projection[10] * linear) / linear + 0.5f;
        return Math.max(0.0f, Math.min(1.0f, d));
    }

    /**
     * The motion of a point that is fixed in the world, as the matrix predicts it: out[0], out[1] in pixels
     * of a width x height image. px, py is the position in pixels (texel centres at +0.5) from the top left,
     * depth the hardware depth there. Returns false when the point lies behind the previous camera.
     */
    public static boolean cameraMotion(float[] clipToPrevClip, int width, int height, double px, double py,
                                       double depth, double[] out) {
        double x = 2.0 * px / width - 1.0;
        double y = 1.0 - 2.0 * py / height;
        double[] c = {x, y, depth, 1.0};
        double[] p = new double[4];
        for (int j = 0; j < 4; j++) {
            double sum = 0.0;
            for (int i = 0; i < 4; i++) {
                sum += c[i] * clipToPrevClip[4 * i + j];
            }
            p[j] = sum;
        }
        if (!(p[3] > 1.0e-9)) {
            return false;
        }
        out[0] = (p[0] / p[3] - x) * 0.5 * width;
        out[1] = -(p[1] / p[3] - y) * 0.5 * height;
        return true;
    }

    /**
     * How well a motion image agrees with the camera matrices. Errors are in pixels of the motion image.
     * Texels of things that move by themselves (entities, the hand, water, clouds) disagree by design, so
     * the share within one pixel is the number to read: near 100 % on static terrain when the conventions
     * are right, near 0 % while the camera moves when a sign, a unit or a matrix is wrong.
     */
    public record Check(int samples, int skipped, double medianError, double p90Error, double within1px,
                        double largestMotion, double largestCameraMotion) {
        public String describe() {
            if (samples == 0) {
                return "matrix check: no samples (sky only)";
            }
            String verdict;
            if (largestCameraMotion < 0.25) {
                verdict = "camera still, move it to test";
            } else if (within1px >= 0.8) {
                verdict = "ok";
            } else if (within1px >= 0.5) {
                verdict = "partly: many moving objects, or an input is wrong";
            } else {
                verdict = "MISMATCH: motion and matrices disagree";
            }
            return String.format(Locale.ROOT,
                "matrix check: %d samples, error median %.2f px, 90 %% below %.2f px, %.0f %% within 1 px, "
                    + "largest motion %.1f px (camera alone %.1f px): %s",
                samples, medianError, p90Error, within1px * 100.0, largestMotion, largestCameraMotion, verdict);
        }
    }

    /**
     * Compares motion[2i], motion[2i + 1] (pixels, +Y down) at texel (xs[i], ys[i]) with hardware depth
     * depth[i] against the matrix. Sky texels (depth 1) and points behind the previous camera are skipped.
     */
    public static Check check(float[] clipToPrevClip, int width, int height, int[] xs, int[] ys, float[] depth,
                              float[] motion) {
        double[] errors = new double[xs.length];
        double[] cam = new double[2];
        int n = 0;
        int skipped = 0;
        int within = 0;
        double largest = 0.0;
        double largestCamera = 0.0;
        for (int i = 0; i < xs.length; i++) {
            double mx = motion[2 * i];
            double my = motion[2 * i + 1];
            if (!(depth[i] < 1.0f) || Double.isNaN(mx) || Double.isNaN(my)
                || !cameraMotion(clipToPrevClip, width, height, xs[i] + 0.5, ys[i] + 0.5, depth[i], cam)) {
                skipped++;
                continue;
            }
            double e = Math.hypot(mx - cam[0], my - cam[1]);
            errors[n++] = e;
            if (e <= 1.0) {
                within++;
            }
            largest = Math.max(largest, Math.hypot(mx, my));
            largestCamera = Math.max(largestCamera, Math.hypot(cam[0], cam[1]));
        }
        if (n == 0) {
            return new Check(0, skipped, 0.0, 0.0, 0.0, 0.0, 0.0);
        }
        double[] sorted = Arrays.copyOf(errors, n);
        Arrays.sort(sorted);
        return new Check(n, skipped, sorted[n / 2], sorted[Math.min(n - 1, (int) (n * 0.9))], within / (double) n,
            largest, largestCamera);
    }
}
