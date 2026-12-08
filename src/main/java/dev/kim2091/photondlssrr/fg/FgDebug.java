package dev.kim2091.photondlssrr.fg;

/**
 * Frame generation's debug options. normalizedMotionScale hands DLSS-G mvecScale = 1 / motion size (what
 * 0.9.0 sent, the reading of the SDK header's comment) instead of 1 (the DLSS-FG guide: the scale turns
 * the values into pixels of the motion image, which they already are).
 */
public record FgDebug(boolean normalizedMotionScale) {
    public static final FgDebug NONE = new FgDebug(false);
}
