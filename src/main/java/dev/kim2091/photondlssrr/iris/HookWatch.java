package dev.kim2091.photondlssrr.iris;

import dev.kim2091.photondlssrr.core.RrStatus;

import net.irisshaders.iris.api.v0.IrisApi;
import net.minecraft.client.Minecraft;

/**
 * Reports, on the OpenGL backend, a composite hook that never runs while a shaderpack renders a world. It
 * reads only Iris's public API, so it works with Iris 1.11.7 and 1.12.
 */
public final class HookWatch {
    static final int FRAMES_BEFORE_WARNING = 240;

    private static int framesWithoutHook;

    private HookWatch() {
    }

    /** Called by the composite hook of either Iris build each time it runs with the mod enabled. */
    public static void hookRan() {
        framesWithoutHook = 0;
    }

    /** Called once per presented frame. */
    public static void afterPresent() {
        try {
            if (Minecraft.getInstance().level == null || !IrisApi.getInstance().isShaderPackInUse()) {
                framesWithoutHook = 0;
                return;
            }
            if (++framesWithoutHook == FRAMES_BEFORE_WARNING) {
                RrStatus.set("Iris", "WARNING: a shaderpack renders the world but the composite hook never ran: "
                    + "Iris layout not recognised (see the mixin lines in latest.log). RR stays off.");
            }
        } catch (Throwable t) {
            framesWithoutHook = 0;
        }
    }
}
