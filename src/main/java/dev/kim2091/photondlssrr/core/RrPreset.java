package dev.kim2091.photondlssrr.core;

/**
 * DLSS Ray Reconstruction render presets NGX is asked for at feature creation. Values are
 * NVSDK_NGX_RayReconstruction_Hint_Render_Preset in nvsdk_ngx_defs_dlssd.h of NGX SDK 310.9.16, which
 * documents only Default, D, E and F as usable: A to C are removed and G to O "reverts to default behavior".
 */
public enum RrPreset {
    /** NVIDIA's default; "may or may not change after OTA". */
    DEFAULT(0, "Default"),
    /** "Transformer model". */
    D(4, "D"),
    /** "Latest transformer model". */
    E(5, "E"),
    /** "Default model RR2". */
    F(6, "F");

    /** The NGX enum value, passed through rr_create's preset argument. */
    public final int ngx;
    /** Short name for status lines and logs. */
    public final String label;

    RrPreset(int ngx, String label) {
        this.ngx = ngx;
        this.label = label;
    }

    public static RrPreset parse(String name) {
        try {
            return name == null ? DEFAULT : valueOf(name);
        } catch (IllegalArgumentException e) {
            return DEFAULT;
        }
    }

    public static RrPreset fromNgx(int value) {
        for (RrPreset p : values()) {
            if (p.ngx == value) {
                return p;
            }
        }
        return DEFAULT;
    }
}
