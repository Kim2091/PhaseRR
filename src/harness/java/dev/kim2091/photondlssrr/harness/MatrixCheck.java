package dev.kim2091.photondlssrr.harness;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.rr.RrMatrices;

import java.util.Locale;

/**
 * Checks the RR matrices on the CPU: a world point given relative to the anchor lands where the scene-space
 * point lands under gbufferModelView, the clip-Y flip negates only clip Y, and transposing twice is exact.
 */
final class MatrixCheck {
    private MatrixCheck() {
    }

    static boolean run() {
        // A 90-degree yaw with a small view-bobbing offset, as gbufferModelView can hold.
        float[] modelView = {0, 0, -1, 0, 0, 1, 0, 0, 1, 0, 0, 0, 0.02f, -0.01f, 0, 1};
        double ax = 1.0e6, ay = 64.0, az = -2.0e5;
        double cx = ax + 1234.5, cy = 70.25, cz = az - 321.75;
        double px = cx + 3.0, py = cy - 1.5, pz = cz + 8.0;

        float[] w2v = RrMatrices.worldToView(modelView, ax, ay, az, cx, cy, cz);
        float[] viaAnchor = RrMatrices.transform(w2v, (float) (px - ax), (float) (py - ay), (float) (pz - az));
        float[] viaScene = RrMatrices.transform(modelView, (float) (px - cx), (float) (py - cy), (float) (pz - cz));
        float viewError = 0.0f;
        for (int i = 0; i < 4; i++) {
            viewError = Math.max(viewError, Math.abs(viaAnchor[i] - viaScene[i]));
        }

        float[] projection = RealFrameTest.camera(0, 16.0f / 10.0f).projection();
        float[] plain = RrMatrices.transform(RrMatrices.viewToClip(projection, false), 0.5f, 0.25f, -4.0f);
        float[] flipped = RrMatrices.transform(RrMatrices.viewToClip(projection, true), 0.5f, 0.25f, -4.0f);
        boolean flipOk = plain[1] != 0.0f && flipped[1] == -plain[1] && flipped[0] == plain[0]
            && flipped[2] == plain[2] && flipped[3] == plain[3];

        float[] twice = RrMatrices.transpose(RrMatrices.transpose(w2v));
        boolean transposeOk = java.util.Arrays.equals(twice, w2v) && RrMatrices.transpose(w2v)[3] == w2v[12];

        boolean pass = viewError < 1.0e-3f && flipOk && transposeOk;
        String summary = String.format(Locale.ROOT,
            "%s: world-to-view error %.2e blocks (anchor 1234 blocks away), clip Y flip %s, transpose %s",
            pass ? "PASS" : "FAIL", viewError, flipOk ? "ok" : "WRONG", transposeOk ? "ok" : "WRONG");
        RrStatus.set("Matrix check", summary);
        return pass;
    }
}
