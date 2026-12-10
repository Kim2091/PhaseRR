package dev.kim2091.photondlssrr.harness;

import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.rr.Jitter;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Checks the jitter on the CPU, no GPU needed ({@code gradlew checkJitter}, part of {@code check} and of the
 * offline harness):
 * <ul>
 * <li>every Halton table entry is the float nearest to the exact Halton (2, 3) value of index phase + 1, minus
 * 0.5, within [-0.5, 0.5);</li>
 * <li>the offsets of every Iris frame counter 0 to 720720, and those of the frame before each, hash to the
 * SHA-256 digests Phase Shaders' {@code tools/jitter_table.py --check} prints for its
 * {@code core/jitter.glsl} (x then y, little-endian float bits), so pack and mod use the very same bits;</li>
 * <li>the R2 scheme still gives the older packs' offsets, half of {@link RrRuntime#r2};</li>
 * <li>the handshake sizes map to their schemes, and an unknown size to none.</li>
 * </ul>
 */
public final class JitterCheck {
    /** From Phase Shaders' tools/jitter_table.py --check (feat/20261210-halton-jitter). */
    static final String PACK_SHA256_CURRENT = "90a398d4eae46a5e9ce9d0de5eed8d3330272038d9b4da1c41ae68fcb0188630";
    static final String PACK_SHA256_PREVIOUS = "724fd873f0b9fd6aff777cff50945683ae944a91d462a5096f90d47138bfbf8e";
    static final int COUNTER_WRAP = 720720;

    private JitterCheck() {
    }

    public static void main(String[] args) {
        boolean pass = run();
        for (String line : RrStatus.lines()) {
            System.out.println(line);
        }
        System.exit(pass ? 0 : 1);
    }

    static boolean run() {
        List<String> wrong = new ArrayList<>();
        Jitter.Scheme h = Jitter.Scheme.HALTON;
        for (int p = 0; p < Jitter.PHASES; p++) {
            check(wrong, "x", p, h.x(p), halton(p + 1, 2));
            check(wrong, "y", p, h.y(p), halton(p + 1, 3));
        }
        String cur;
        String prev;
        try {
            MessageDigest dc = MessageDigest.getInstance("SHA-256");
            MessageDigest dp = MessageDigest.getInstance("SHA-256");
            ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            for (int c = 0; c <= COUNTER_WRAP; c++) {
                // The frame before counter 0 is Iris's 720719; 72 divides 720720, so c - 1 gives its phase.
                int before = c == 0 ? COUNTER_WRAP - 1 : c - 1;
                dc.update(b.clear().putFloat(h.x(c)).putFloat(h.y(c)).array());
                dp.update(b.clear().putFloat(h.x(before)).putFloat(h.y(before)).array());
            }
            cur = HexFormat.of().formatHex(dc.digest());
            prev = HexFormat.of().formatHex(dp.digest());
        } catch (Exception e) {
            cur = prev = "error: " + e;
        }
        if (!cur.equals(PACK_SHA256_CURRENT)) {
            wrong.add("counters 0.." + COUNTER_WRAP + " hash " + cur + ", the pack's " + PACK_SHA256_CURRENT);
        }
        if (!prev.equals(PACK_SHA256_PREVIOUS)) {
            wrong.add("previous frames hash " + prev + ", the pack's " + PACK_SHA256_PREVIOUS);
        }
        for (int c : new int[] {0, 1, 17017, 650000, 720719}) {
            if (Jitter.Scheme.R2.x(c) != 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_X, c)
                || Jitter.Scheme.R2.y(c) != 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_Y, c)) {
                wrong.add("R2 offsets of counter " + c + " changed");
            }
        }
        if (Jitter.forHandshakeBytes(16) != Jitter.Scheme.R2 || Jitter.forHandshakeBytes(32) != Jitter.Scheme.HALTON
            || Jitter.forHandshakeBytes(48) != null || Jitter.forHandshakeBytes(0) != null) {
            wrong.add("handshake sizes map to the wrong schemes");
        }
        boolean pass = wrong.isEmpty();
        String summary = pass
            ? "PASS: " + Jitter.PHASES + " Halton (2, 3) phases are the nearest floats; counters 0.." + COUNTER_WRAP
                + " match the pack bit for bit (sha256 " + cur.substring(0, 16) + ", previous " + prev.substring(0, 16)
                + "); R2 unchanged; handshake sizes 16/32"
            : "FAIL: " + String.join("; ", wrong.subList(0, Math.min(8, wrong.size())));
        RrStatus.set("Jitter check", summary);
        return pass;
    }

    /** The exact Halton value of index i in base, minus 0.5. */
    private static BigDecimal halton(int i, int base) {
        long num = 0;
        long den = 1;
        for (int k = i; k > 0; k /= base) {
            num = num * base + k % base;
            den *= base;
        }
        // num / den with the digits reversed: num was built most significant first from the least.
        return new BigDecimal(num).divide(new BigDecimal(den), new MathContext(60)).subtract(new BigDecimal("0.5"));
    }

    private static void check(List<String> wrong, String axis, int phase, float got, BigDecimal exact) {
        BigDecimal err = new BigDecimal(got).subtract(exact).abs();
        BigDecimal up = new BigDecimal(Math.nextUp(got)).subtract(exact).abs();
        BigDecimal down = new BigDecimal(Math.nextDown(got)).subtract(exact).abs();
        if (err.compareTo(up) > 0 || err.compareTo(down) > 0 || got < -0.5f || got >= 0.5f) {
            wrong.add(axis + " of phase " + phase + " is " + got + ", exact " + exact.round(new MathContext(12)));
        }
    }
}
