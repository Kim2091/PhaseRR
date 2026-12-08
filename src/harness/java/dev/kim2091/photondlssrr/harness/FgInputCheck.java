package dev.kim2091.photondlssrr.harness;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgInputs;
import dev.kim2091.photondlssrr.rr.CameraView;

import java.util.Locale;
import java.util.Random;

import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector4d;

/**
 * Checks frame generation's input conventions on the CPU. It builds two cameras as Iris reports them,
 * computes the motion and linear depth of world points the way the pack's guide pass does (render pixels,
 * current to previous, rows from the bottom, +Y up), turns them into what the mod hands DLSS-G (upright
 * rows, +Y down, hardware depth) and asks {@link FgInputs#check} whether the clip-to-previous-clip matrix
 * predicts the same motion. A transposed matrix and motion with the wrong Y sign must fail the same check.
 * Needs no GPU: {@code java -cp ... dev.kim2091.photondlssrr.harness.FgInputCheck}.
 */
final class FgInputCheck {
    private FgInputCheck() {
    }

    public static void main(String[] args) {
        boolean pass = run();
        System.out.println(RrStatus.get("Frame generation input check"));
        System.exit(pass ? 0 : 1);
    }

    static boolean run() {
        int width = 1720;
        int height = 720;
        float[] projection = new Matrix4f().perspective((float) Math.toRadians(70.0), 3440.0f / 1440.0f, 0.05f,
            1024.0f).get(new float[16]);
        // Far from the origin, turning and strafing between the frames; the anchor is 900 blocks away.
        double[] anchor = {1.0e6, 64.0, -2.0e5};
        CameraView previous = new CameraView(view(0.30, -0.10), projection, anchor[0] + 900.0, 70.0,
            anchor[2] - 310.0);
        CameraView current = new CameraView(view(0.36, -0.07), projection, anchor[0] + 900.4, 70.1,
            anchor[2] - 309.7);

        Matrix4d proj = new Matrix4d(new Matrix4f().set(projection));
        Matrix4d curView = new Matrix4d(new Matrix4f().set(current.modelView()));
        Matrix4d prevView = new Matrix4d(new Matrix4f().set(previous.modelView()));
        Random random = new Random(7);
        int n = 256;
        int[] xs = new int[n];
        int[] ys = new int[n];
        float[] depth = new float[n];
        float[] motion = new float[2 * n];
        int made = 0;
        while (made < n) {
            // A point in front of the current camera, 1 to 300 blocks away, anywhere on screen.
            double ndcX = random.nextDouble() * 1.9 - 0.95;
            double ndcY = random.nextDouble() * 1.9 - 0.95;
            double distance = 1.0 + Math.pow(random.nextDouble(), 2.0) * 299.0;
            // The texel that holds the direction, and the point at that texel's centre.
            int gx = (int) ((ndcX * 0.5 + 0.5) * width);
            int gy = (int) ((ndcY * 0.5 + 0.5) * height);
            double cx = (gx + 0.5) / width * 2.0 - 1.0;
            double cy = (gy + 0.5) / height * 2.0 - 1.0;
            Vector4d centre = new Matrix4d(proj).invert().transform(new Vector4d(cx, cy, 0.5, 1.0));
            centre.div(centre.w);
            centre.mul(distance / -centre.z);
            centre.w = 1.0;
            Vector4d scene = new Matrix4d(curView).invert().transform(new Vector4d(centre));

            // The pack: both ends through the unjittered matrices, the previous end relative to the previous
            // camera (core/motion.glsl), in render pixels with +Y up; linear depth is the view distance.
            Vector4d curClip = new Matrix4d(proj).mul(curView).transform(new Vector4d(scene));
            Vector4d prevScene = new Vector4d(scene.x + current.x() - previous.x(), scene.y + current.y()
                - previous.y(), scene.z + current.z() - previous.z(), 1.0);
            Vector4d prevClip = new Matrix4d(proj).mul(prevView).transform(prevScene);
            if (curClip.w <= 1e-6 || prevClip.w <= 1e-6) {
                continue;
            }
            double mx = (prevClip.x / prevClip.w - curClip.x / curClip.w) * 0.5 * width;
            double my = (prevClip.y / prevClip.w - curClip.y / curClip.w) * 0.5 * height;
            float linear = (float) -new Matrix4d(curView).transform(new Vector4d(scene)).z;

            // The mod: rows from the top, motion Y negated, hardware depth of the frame's projection.
            xs[made] = gx;
            ys[made] = height - 1 - gy;
            motion[2 * made] = (float) mx;
            motion[2 * made + 1] = (float) -my;
            depth[made] = FgInputs.hardwareDepth(projection, linear);
            made++;
        }

        float[] matrix = FgInputs.clipToPrevClip(current, previous, anchor);
        FgInputs.Check good = FgInputs.check(matrix, width, height, xs, ys, depth, motion);

        float[] transposed = new float[16];
        for (int r = 0; r < 4; r++) {
            for (int c = 0; c < 4; c++) {
                transposed[4 * r + c] = matrix[4 * c + r];
            }
        }
        FgInputs.Check wrongMatrix = FgInputs.check(transposed, width, height, xs, ys, depth, motion);
        float[] unflipped = motion.clone();
        for (int i = 0; i < n; i++) {
            unflipped[2 * i + 1] = -unflipped[2 * i + 1];
        }
        FgInputs.Check wrongSign = FgInputs.check(matrix, width, height, xs, ys, depth, unflipped);

        boolean pass = good.samples() == n && good.p90Error() < 0.05 && good.largestCameraMotion() > 20.0
            && wrongMatrix.within1px() < 0.2 && wrongSign.within1px() < 0.2;
        RrStatus.set("Frame generation input check", String.format(Locale.ROOT,
            "%s: %s; transposed matrix %.0f %% within 1 px, unflipped motion Y %.0f %% within 1 px",
            pass ? "PASS" : "FAIL", good.describe(), wrongMatrix.within1px() * 100.0,
            wrongSign.within1px() * 100.0));
        return pass;
    }

    /** A gbufferModelView: the camera at the origin, turned by yaw then pitch (radians). */
    private static float[] view(double yaw, double pitch) {
        return new Matrix4f().rotateX((float) pitch).rotateY((float) yaw).get(new float[16]);
    }
}
