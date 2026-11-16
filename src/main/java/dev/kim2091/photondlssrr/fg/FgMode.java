package dev.kim2091.photondlssrr.fg;

/** Frame generation modes: how many frames DLSS-G generates between two real frames. */
public enum FgMode {
    OFF(-1),
    PRESENT_ONLY(0),
    X2(1),
    X3(2),
    X4(3);

    /** Generated frames per real frame; -1 means the mod does not present. */
    public final int generated;

    FgMode(int generated) {
        this.generated = generated;
    }

    public static FgMode parse(String s) {
        try {
            return s == null ? OFF : valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return OFF;
        }
    }
}
