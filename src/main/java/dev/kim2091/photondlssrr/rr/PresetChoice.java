package dev.kim2091.photondlssrr.rr;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.core.RrStatus;

/**
 * Which RR preset a runtime asks NGX for. A preset NGX would not create the feature with falls back to
 * Default once: later re-creations (resize, mode change) go straight to Default until the preset setting
 * changes, so a rejected preset is not retried every time the feature is rebuilt.
 */
public final class PresetChoice {
    public static final String STATUS = "RR preset";

    /** The preset setting the live feature was made for, or null before the first one. */
    private RrPreset madeFor;
    private RrPreset rejected;
    private String rejectedReason;
    private String text = RrPreset.DEFAULT.label;

    /** True when the preset setting differs from the one the live feature was made for. */
    public boolean changed(RrPreset setting) {
        return madeFor != null && madeFor != setting;
    }

    /** The preset to create the next feature with. */
    public RrPreset toTry(RrPreset setting) {
        if (setting != rejected) {
            rejected = null;
            rejectedReason = null;
            return setting;
        }
        return RrPreset.DEFAULT;
    }

    /** Records a created feature: setting is the configured preset, used the one NGX created it with. */
    public void created(RrPreset setting, RrPreset used, String fallbackReason) {
        madeFor = setting;
        if (fallbackReason != null) {
            rejected = setting;
            rejectedReason = fallbackReason;
        }
        if (used == setting) {
            text = used.label;
        } else {
            text = used.label + " (fallback: NGX did not create RR with preset " + setting.label + ": "
                + rejectedReason + ")";
        }
        RrStatus.setIfChanged(STATUS, text);
        if (fallbackReason != null) {
            RrLog.warn("DLSS-RR preset " + setting.label + " stays on preset " + used.label
                + " until the preset setting changes");
        }
    }

    /** The preset in use, as the status line and the feature line show it. */
    public String describe() {
        return text;
    }
}
