package dev.kim2091.photondlssrr.harness;

import com.mojang.blaze3d.platform.NativeImage;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.map.MapPixels;
import dev.kim2091.photondlssrr.map.UploadQueue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import net.minecraft.world.level.material.MapColor;

import org.lwjgl.system.MemoryUtil;

/**
 * Checks the map texture budget on the CPU. The queue serves a burst of dirty maps within the expected
 * frames, never goes over its budget, serves maps that stay dirty every frame in turn, and admits first
 * uploads as configured. {@link MapPixels} writes the same pixels as vanilla's per-pixel loop; both loops
 * are timed per map, with the colour comparison that skips unchanged updates. The pixel part needs Minecraft's classes and LWJGL on the
 * classpath ({@code main} of this class); without them, as in {@code runHarness}, it is skipped.
 */
public final class MapBudgetCheck {
    private MapBudgetCheck() {
    }

    public static void main(String[] args) {
        boolean pass = run();
        for (String line : RrStatus.lines()) {
            System.out.println(line);
        }
        System.exit(pass ? 0 : 1);
    }

    static boolean run() {
        String queue = queueCheck();
        String pixels = minecraftPresent() ? pixelCheck() : "skipped (Minecraft is not on the classpath)";
        boolean pass = queue.startsWith("ok") && !pixels.startsWith("WRONG");
        RrStatus.set("Map budget check", (pass ? "PASS" : "FAIL") + ": queue " + queue + "; pixels " + pixels);
        return pass;
    }

    private static boolean minecraftPresent() {
        try {
            Class.forName("com.mojang.blaze3d.platform.NativeImage", false, MapBudgetCheck.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static String queueCheck() {
        // A burst: 300 maps due at once, each asking every frame until it updates.
        UploadQueue<Integer> q = new UploadQueue<>();
        List<Integer> due = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            due.add(i);
        }
        int frames = 0;
        while (!due.isEmpty() && frames < 1000) {
            q.beginFrame(16, 0);
            frames++;
            due.removeIf(k -> q.admit(k, false, true));
            if (q.admitted() > 16) {
                return "WRONG: " + q.admitted() + " updates in one frame with a budget of 16";
            }
        }
        if (frames != 19) {
            return "WRONG: a burst of 300 took " + frames + " frames at 16 per frame (expected 19)";
        }

        // Fairness: 20 maps re-dirty every frame and ask in the same order; the budget is 4.
        UploadQueue<Integer> f = new UploadQueue<>();
        int[] lastServed = new int[20];
        int worstGap = 0;
        for (int frame = 1; frame <= 200; frame++) {
            f.beginFrame(4, 0);
            for (int k = 0; k < 20; k++) {
                if (f.admit(k, false, true)) {
                    worstGap = Math.max(worstGap, frame - lastServed[k]);
                    lastServed[k] = frame;
                }
            }
        }
        for (int k = 0; k < 20; k++) {
            worstGap = Math.max(worstGap, 201 - lastServed[k]);
        }
        if (worstGap > 6) {
            return "WRONG: a map that stays dirty waited " + worstGap + " frames (20 maps, budget 4)";
        }

        // First uploads: always admitted outside item frames, up to the extra cap inside them.
        UploadQueue<Integer> u = new UploadQueue<>();
        u.beginFrame(2, 6);
        int inFrames = 0;
        for (int k = 0; k < 20; k++) {
            inFrames += u.admit(k, true, true) ? 1 : 0;
        }
        int outside = 0;
        for (int k = 100; k < 120; k++) {
            outside += u.admit(k, true, false) ? 1 : 0;
        }
        if (inFrames != 8 || outside != 20) {
            return "WRONG: first uploads admitted " + inFrames + " of 20 in frames (expected 8), " + outside
                + " of 20 outside (expected 20)";
        }

        UploadQueue<Integer> unlimited = new UploadQueue<>();
        unlimited.beginFrame(0, 0);
        for (int k = 0; k < 500; k++) {
            if (!unlimited.admit(k, k % 2 == 0, true)) {
                return "WRONG: a budget of 0 turned an update away";
            }
        }
        return "ok (burst of 300 in 19 frames at 16, worst wait " + worstGap + " frames for 20 always-dirty maps "
            + "at 4, first uploads capped in frames only)";
    }

    private static String pixelCheck() {
        int size = MapPixels.SIZE;
        byte[] colors = new byte[size * size];
        Random random = new Random(1234);
        for (int i = 0; i < colors.length; i++) {
            colors[i] = (byte) (i < 256 ? i : random.nextInt(256));
        }
        try (NativeImage vanilla = new NativeImage(size, size, true);
             NativeImage fast = new NativeImage(size, size, true)) {
            vanillaWrite(vanilla, colors);
            if (!MapPixels.write(fast, colors)) {
                return "WRONG: the fast path refused a 128x128 RGBA image";
            }
            int mismatch = mismatches(vanilla, fast);
            if (mismatch != 0) {
                return "WRONG: " + mismatch + " pixels differ from vanilla";
            }
            colors[size * size - 1] ^= 4;
            MapPixels.write(fast, colors);
            vanillaWrite(vanilla, colors);
            if (mismatches(vanilla, fast) != 0) {
                return "WRONG: pixels differ from vanilla after an update";
            }
            try (NativeImage small = new NativeImage(64, 64, true)) {
                if (MapPixels.write(small, colors)) {
                    return "WRONG: the fast path took a 64x64 image";
                }
            }

            int maps = 2000;
            long sink = 0;
            for (int round = 0; round < 3; round++) {
                for (int i = 0; i < maps; i++) {
                    vanillaWrite(vanilla, colors);
                    sink += MapPixels.write(fast, colors) ? 1 : 0;
                }
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < maps; i++) {
                colors[i & 16383] ^= 1;
                vanillaWrite(vanilla, colors);
            }
            long t1 = System.nanoTime();
            for (int i = 0; i < maps; i++) {
                colors[i & 16383] ^= 1;
                sink += MapPixels.write(fast, colors) ? 1 : 0;
            }
            byte[] last = colors.clone();
            long t2 = System.nanoTime();
            for (int i = 0; i < maps; i++) {
                sink += java.util.Arrays.equals(last, colors) ? 1 : 0;
            }
            long t3 = System.nanoTime();
            double vanillaUs = (t1 - t0) / 1000.0 / maps;
            double fastUs = (t2 - t1) / 1000.0 / maps;
            double compareUs = (t3 - t2) / 1000.0 / maps;
            return String.format(Locale.ROOT, "ok (same as vanilla for all 256 ids; per map: vanilla loop %.1f us, "
                + "table %.1f us (%.1fx), unchanged-colour compare %.2f us) [%d]", vanillaUs, fastUs,
                vanillaUs / fastUs, compareUs, sink & 1);
        }
    }

    /** The pixel loop of MapTextureManager.MapInstance.updateTextureIfNeeded. */
    private static void vanillaWrite(NativeImage image, byte[] colors) {
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                image.setPixel(x, y, MapColor.getColorFromPackedId(colors[x + y * 128]));
            }
        }
    }

    private static int mismatches(NativeImage a, NativeImage b) {
        int n = 0;
        for (int i = 0; i < MapPixels.SIZE * MapPixels.SIZE; i++) {
            if (MemoryUtil.memGetInt(a.getPointer() + 4L * i) != MemoryUtil.memGetInt(b.getPointer() + 4L * i)) {
                n++;
            }
        }
        return n;
    }
}
