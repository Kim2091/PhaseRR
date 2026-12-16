package dev.kim2091.photondlssrr.harness;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.motion.PartHistory;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.Locale;
import java.util.Random;

import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * Checks the entity motion delta on the CPU: for random part poses and camera moves, D applied to a
 * vertex's position in this frame lands on the position the same model-local point had in the previous
 * frame, shifted into this frame's camera space. A singular pose, a 20-block jump, a part first seen this
 * frame and a history from two frames ago all give no delta; a part far from the camera turning in
 * place keeps it. Also times the per-part work of a frame
 * with 1000 parts (the hash lookups and the delta), which is not a pass criterion.
 */
final class PoseDeltaCheck {
    private static final int TRIALS = 500;
    private static final int POINTS = 10;
    private static final float TOLERANCE = 1.0e-5f;

    private PoseDeltaCheck() {
    }

    static boolean run() {
        Random rng = new Random(20261109L);
        Matrix4f delta = new Matrix4f();
        Matrix4f scratch = new Matrix4f();
        Vector3f now = new Vector3f();
        Vector3f expected = new Vector3f();
        float maxError = 0.0f;
        int invalidTrials = 0;
        for (int t = 0; t < TRIALS; t++) {
            Matrix4f prev = randomPose(rng);
            Matrix4f cur = moved(prev, rng);
            float dx = range(rng, 1.0f);
            float dy = range(rng, 0.5f);
            float dz = range(rng, 1.0f);
            PartHistory h = new PartHistory();
            h.update(41, prev, 0.0f, 0.0f, 0.0f, delta, scratch);
            if (!h.update(42, cur, dx, dy, dz, delta, scratch)) {
                invalidTrials++;
                continue;
            }
            for (int i = 0; i < POINTS; i++) {
                float px = range(rng, 1.0f);
                float py = range(rng, 1.5f);
                float pz = range(rng, 1.0f);
                cur.transformPosition(px, py, pz, now);
                delta.transformPosition(now);
                prev.transformPosition(px, py, pz, expected).add(dx, dy, dz);
                maxError = Math.max(maxError, now.distance(expected));
            }
        }

        PartHistory singular = new PartHistory();
        Matrix4f pose = randomPose(rng);
        singular.update(1, pose, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean singularOk = !singular.update(2, new Matrix4f(pose).scale(1.0f, 0.0f, 1.0f), 0.0f, 0.0f, 0.0f,
            delta, scratch);

        PartHistory jump = new PartHistory();
        jump.update(1, pose, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean jumpOk = !jump.update(2, new Matrix4f(pose).translateLocal(20.0f, 0.0f, 0.0f), 0.0f, 0.0f, 0.0f,
            delta, scratch);
        PartHistory cameraJump = new PartHistory();
        cameraJump.update(1, pose, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean cameraJumpOk = !cameraJump.update(2, pose, 0.0f, 0.0f, 20.0f, delta, scratch);

        // A part 100 blocks from the camera turning 30 degrees about its own origin: D's translation is
        // about 50 blocks, but the part did not move, so it keeps its delta.
        PartHistory farTurn = new PartHistory();
        Matrix4f far = new Matrix4f().translation(0.0f, 0.0f, -100.0f);
        farTurn.update(1, far, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean farTurnOk = farTurn.update(2, new Matrix4f(far).rotateY((float) Math.toRadians(30.0)), 0.0f, 0.0f,
            0.0f, delta, scratch);

        PartHistory first = new PartHistory();
        boolean firstOk = !first.update(7, pose, 0.0f, 0.0f, 0.0f, delta, scratch);

        PartHistory stale = new PartHistory();
        stale.update(1, pose, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean staleOk = !stale.update(3, pose, 0.0f, 0.0f, 0.0f, delta, scratch);

        PartHistory still = new PartHistory();
        still.update(1, pose, 0.0f, 0.0f, 0.0f, delta, scratch);
        boolean stillOk = still.update(2, pose, 0.0f, 0.0f, 0.0f, delta, scratch)
            && delta.equals(new Matrix4f(), 1.0e-5f);

        boolean pass = maxError < TOLERANCE && invalidTrials == 0 && singularOk && jumpOk && cameraJumpOk && firstOk
            && staleOk && stillOk && farTurnOk;
        String summary = String.format(Locale.ROOT,
            "%s: max error %.2e blocks over %d poses x %d points (%d without delta), singular %s, 20-block part "
                + "jump %s, 20-block camera jump %s, first sight %s, two frames old %s, still part %s, far part turning %s",
            pass ? "PASS" : "FAIL", maxError, TRIALS, POINTS, invalidTrials, ok(singularOk), ok(jumpOk),
            ok(cameraJumpOk), ok(firstOk), ok(staleOk), ok(stillOk), ok(farTurnOk));
        RrStatus.set("Pose delta check", summary);
        RrStatus.set("Pose delta timing", time(rng));
        return pass;
    }

    /** Times frames of 1000 parts, each looked up the way EntityMotion.onPart does it. */
    private static String time(Random rng) {
        int partCount = 1000;
        Matrix4f[] poses = new Matrix4f[partCount];
        Object[] parts = new Object[partCount];
        for (int i = 0; i < partCount; i++) {
            poses[i] = randomPose(rng);
            parts[i] = new Object();
        }
        Long2ObjectOpenHashMap<PartHistory> history = new Long2ObjectOpenHashMap<>(2048);
        Long2IntOpenHashMap occurrences = new Long2IntOpenHashMap(2048);
        Matrix4f delta = new Matrix4f();
        Matrix4f scratch = new Matrix4f();
        int frames = 2000;
        int warmup = 1000;
        long start = 0;
        int valid = 0;
        for (int frame = 0; frame < frames; frame++) {
            if (frame == warmup) {
                start = System.nanoTime();
            }
            occurrences.clear();
            for (int i = 0; i < partCount; i++) {
                long key = (1L << 62) | (i / 20);
                long base = HashCommon.mix(HashCommon.mix(key) + System.identityHashCode(parts[i]));
                int occurrence = occurrences.addTo(base, 1);
                long id = HashCommon.mix(base + occurrence);
                PartHistory h = history.get(id);
                if (h == null) {
                    h = new PartHistory();
                    history.put(id, h);
                }
                if (h.update(frame, poses[i], 0.01f, 0.0f, 0.02f, delta, scratch)) {
                    valid++;
                }
            }
        }
        double usPerFrame = (System.nanoTime() - start) / 1000.0 / (frames - warmup);
        return String.format(Locale.ROOT, "%.1f us per frame of %d parts (%.0f ns per part), %d deltas",
            usPerFrame, partCount, usPerFrame * 1000.0 / partCount, valid);
    }

    /** A part pose as a model builds it: entity offset from the camera, yaw, model scale, limb pivot and rotation. */
    private static Matrix4f randomPose(Random rng) {
        return new Matrix4f()
            .translate(range(rng, 8.0f), range(rng, 3.0f), range(rng, 8.0f))
            .rotateY(range(rng, (float) Math.PI))
            .scale(-0.9375f, -0.9375f, 0.9375f)
            .translate(range(rng, 0.4f), range(rng, 1.5f), range(rng, 0.4f))
            .rotateXYZ(range(rng, 1.2f), range(rng, 1.2f), range(rng, 1.2f))
            .scale(0.5f + rng.nextFloat(), 0.5f + rng.nextFloat(), 0.5f + rng.nextFloat());
    }

    /** The same part one frame later: the entity walked and turned a little and the limb swung. */
    private static Matrix4f moved(Matrix4f prev, Random rng) {
        return new Matrix4f()
            .translate(range(rng, 0.3f), range(rng, 0.1f), range(rng, 0.3f))
            .mul(prev)
            .rotateX(range(rng, 0.3f))
            .rotateZ(range(rng, 0.2f));
    }

    private static float range(Random rng, float half) {
        return (rng.nextFloat() * 2.0f - 1.0f) * half;
    }

    private static String ok(boolean b) {
        return b ? "ok" : "WRONG";
    }
}
