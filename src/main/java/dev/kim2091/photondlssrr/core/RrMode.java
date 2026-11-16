package dev.kim2091.photondlssrr.core;

/** DLSS-RR scale modes. AUTO takes the mode whose scale is closest to the pack's render scale. */
public enum RrMode {
    AUTO(-1, 0.0f),
    DLAA(0, 1.0f),
    QUALITY(1, 0.667f),
    BALANCED(2, 0.58f),
    PERFORMANCE(3, 0.5f),
    ULTRA_PERFORMANCE(4, 0.333f);

    /** rr_mode value in rr_shim.h; -1 for AUTO. */
    public final int ngx;
    /** Render scale of the mode, as the pack's DLSS_RR_MODE option uses it. */
    public final float scale;

    RrMode(int ngx, float scale) {
        this.ngx = ngx;
        this.scale = scale;
    }

    public static RrMode closestTo(float scale) {
        RrMode best = DLAA;
        for (RrMode m : values()) {
            if (m != AUTO && Math.abs(m.scale - scale) < Math.abs(best.scale - scale)) {
                best = m;
            }
        }
        return best;
    }

    public static RrMode parse(String name) {
        try {
            return name == null ? AUTO : valueOf(name);
        } catch (IllegalArgumentException e) {
            return AUTO;
        }
    }
}
