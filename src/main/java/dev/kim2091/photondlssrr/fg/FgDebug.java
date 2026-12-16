package dev.kim2091.photondlssrr.fg;

/**
 * Frame generation's debug options. normalizedMotionScale hands DLSS-G mvecScale = 1 / motion size (what
 * 0.9.0 sent, the reading of the SDK header's comment) instead of 1 (the DLSS-FG guide: the scale turns
 * the values into pixels of the motion image, which they already are). view shows one of DLSS-G's inputs
 * in place of the game frame, without generated frames. checkInputs compares the motion image with the
 * motion the camera matrices predict, once a second.
 */
public record FgDebug(boolean normalizedMotionScale, View view, boolean checkInputs) {
    /** Which input the frame is replaced with. */
    public enum View {
        OFF, MOTION, DEPTH, UI, HUDLESS;

        public static View parse(String s) {
            try {
                return s == null ? OFF : valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return OFF;
            }
        }
    }

    public static final FgDebug NONE = new FgDebug(false, View.OFF, false);
}
