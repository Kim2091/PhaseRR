package dev.kim2091.photondlssrr.rr;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrStatus;

/**
 * The pack's projection jitter, which RR, frame generation and the full-window depth must all use with the
 * very offsets the pack rasterised with. Two sequences exist, and the pack says which one it uses by the size
 * of its handshake buffer (bufferObject.10):
 * <ul>
 * <li>32 bytes: {@link Scheme#HALTON}, Halton (2, 3) over {@value #PHASES} phases from a table of float bits
 * (Phase Shaders' {@code core/jitter.glsl}, written by its {@code tools/jitter_table.py}); phase p = frame
 * counter mod 72 is Halton index p + 1. Identical bits on both sides for every frame counter, no float
 * product of a growing counter. 72 = 8 x 3^2 is NVIDIA's phase count for render scale 1/3, the pack's
 * smallest, and divides Iris's counter wrap 720720.</li>
 * <li>16 bytes: {@link Scheme#R2}, the R2-like sequence of packs before 2026-12-10, frac(a n + 0.5) - 0.5 in
 * float, kept so an older pack still gets its own offsets.</li>
 * </ul>
 * Any other size is refused ({@link #forHandshakeBytes} returns null) and RR stays off with the reason on
 * its status line: a pack with a newer sequence is never run with the wrong offsets.
 */
public final class Jitter {
    /** The Halton table's phase count, the same as the pack's RR_JITTER_PHASES. */
    public static final int PHASES = 72;
    /** Handshake buffer sizes that declare a sequence. */
    public static final int R2_HANDSHAKE_BYTES = 16;
    public static final int HALTON_HANDSHAKE_BYTES = 32;

    public enum Scheme {
        R2("R2 (pack before 2026-12-10: update Phase Shaders for the Halton jitter)"),
        HALTON("Halton (2, 3), 72 phases");

        private final String description;

        Scheme(String description) {
            this.description = description;
        }

        /** The X offset of frame counter c, in render pixels within [-0.5, 0.5]. */
        public float x(int c) {
            return this == HALTON ? Float.intBitsToFloat(HALTON_BITS[2 * Math.floorMod(c, PHASES)])
                : 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_X, c);
        }

        /** The Y offset of frame counter c, in render pixels within [-0.5, 0.5]. */
        public float y(int c) {
            return this == HALTON ? Float.intBitsToFloat(HALTON_BITS[2 * Math.floorMod(c, PHASES) + 1])
                : 0.5f * RrRuntime.r2(RrRuntime.JITTER_A_Y, c);
        }

        public String description() {
            return description;
        }
    }

    // x, y of each phase as float bits: Halton (2, 3) of index phase + 1, minus 0.5, the nearest float.
    private static final int[] HALTON_BITS = {
        0x00000000, 0xbe2aaaab, 0xbe800000, 0x3e2aaaab, 0x3e800000, 0xbec71c72, 0xbec00000, 0xbd638e39,
        0x3e000000, 0x3e8e38e4, 0xbe000000, 0xbe8e38e4, 0x3ec00000, 0x3d638e39, 0xbee00000, 0x3ec71c72,
        0x3d800000, 0xbeed097b, 0xbe400000, 0xbe04bda1, 0x3ea00000, 0x3e5097b4, 0xbea00000, 0xbeb425ed,
        0x3e400000, 0xbc97b426, 0xbd800000, 0x3ea12f68, 0x3ee00000, 0xbe7684be, 0xbef00000, 0x3dbda12f,
        0x3d000000, 0x3eda12f7, 0xbe600000, 0xbeda12f7, 0x3e900000, 0xbdbda12f, 0xbeb00000, 0x3e7684be,
        0x3e200000, 0xbea12f68, 0xbdc00000, 0x3c97b426, 0x3ed00000, 0x3eb425ed, 0xbed00000, 0xbe5097b4,
        0x3dc00000, 0x3e04bda1, 0xbe200000, 0x3eed097b, 0x3eb00000, 0xbef9add4, 0xbe900000, 0xbe1e0652,
        0x3e600000, 0x3e374f03, 0xbd000000, 0xbec0ca46, 0x3ef00000, 0xbd30fcd7, 0xbef80000, 0x3e948b10,
        0x3c800000, 0xbe87e6b7, 0xbe700000, 0x3d8b0fcd, 0x3e880000, 0x3ecd6e9e, 0xbeb80000, 0xbee6b74f,
        0x3e100000, 0xbdf03291, 0xbde00000, 0x3e5d3c0d, 0x3ec80000, 0xbeadd3c1, 0xbed80000, 0xbbca4588,
        0x3da00000, 0x3ea78195, 0xbe300000, 0xbe69e065, 0x3ea80000, 0x3dd6e9e0, 0xbe980000, 0x3ee06523,
        0x3e500000, 0xbed3c0ca, 0xbd400000, 0xbda4587e, 0x3ee80000, 0x3e81948b, 0xbee80000, 0xbe9add3c,
        0x3d400000, 0x3cfcd6ea, 0xbe500000, 0x3eba7819, 0x3e980000, 0xbe43f35c, 0xbea80000, 0x3e1161fa,
        0x3e300000, 0x3ef35ba8, 0xbda00000, 0xbef35ba8, 0x3ed80000, 0xbe1161fa, 0xbec80000, 0x3e43f35c,
        0x3de00000, 0xbeba7819, 0xbe100000, 0xbcfcd6ea, 0x3eb80000, 0x3e9add3c, 0xbe880000, 0xbe81948b,
        0x3e700000, 0x3da4587e, 0xbc800000, 0x3ed3c0ca, 0x3ef80000, 0xbee06523, 0xbefc0000, 0xbdd6e9e0,
        0x3c000000, 0x3e69e065, 0xbe780000, 0xbea78195, 0x3e840000, 0x3bca4588, 0xbebc0000, 0x3eadd3c1,
        0x3e080000, 0xbe5d3c0d, 0xbdf00000, 0x3df03291, 0x3ec40000, 0x3ee6b74f, 0xbedc0000, 0xbecd6e9e,
    };

    private static volatile Scheme current = Scheme.HALTON;

    private Jitter() {
    }

    /** The sequence a handshake buffer of this many bytes declares, or null for a size this mod does not know. */
    public static Scheme forHandshakeBytes(long bytes) {
        if (bytes == HALTON_HANDSHAKE_BYTES) {
            return Scheme.HALTON;
        }
        return bytes == R2_HANDSHAKE_BYTES ? Scheme.R2 : null;
    }

    /** The reason a handshake buffer of this many bytes is refused, for the RR status line. */
    public static String unknownSize(long bytes) {
        return "buffer 10 is " + bytes + " bytes; this mod knows 16 (R2 jitter) and 32 (Halton jitter). "
            + "The pack uses a jitter this mod does not know: update PhaseRR";
    }

    /** Called by the Iris hooks once the pack's buffers passed the check; logs and shows a change of sequence. */
    public static void use(Scheme scheme) {
        if (scheme != current || RrStatus.get(STATUS) == null) {
            current = scheme;
            RrStatus.set(STATUS, scheme.description());
            if (scheme == Scheme.R2) {
                RrLog.warn("The shaderpack uses the older R2 jitter (16-byte handshake buffer); RR follows it. "
                    + "Update Phase Shaders for the Halton jitter DLSS is trained on");
            }
        }
    }

    /** The sequence of the pack the hooks saw last (Halton until a hook saw one). */
    public static Scheme current() {
        return current;
    }

    /** The status line's name. */
    public static final String STATUS = "Jitter";
}
