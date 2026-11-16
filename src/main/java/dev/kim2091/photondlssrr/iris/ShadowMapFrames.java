package dev.kim2091.photondlssrr.iris;

import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.saveddata.maps.MapId;

/**
 * Decides which map work of item frames Iris's shadow pass can skip. Iris cancels every map draw in the
 * shadow pass, so the map's render state, its texture upload and the map item's model are never used there.
 * The frame's own model still draws into the shadow map and is left alone.
 */
public final class ShadowMapFrames {
    private static volatile boolean enabled = true;

    private ShadowMapFrames() {
    }

    public static void setEnabled(boolean on) {
        enabled = on;
    }

    /** Whether the skip is on and can take effect (Iris is loaded). */
    public static boolean active() {
        return enabled && IrisPresence.LOADED;
    }

    /**
     * True while Iris renders its shadow pass with the skip on. This is the flag Iris's own map draw cancel
     * reads, and it covers both extraction and submission of the shadow pass's entities on Iris 1.11.7 and 1.12.
     * The Iris class is only touched when Iris is loaded.
     */
    public static boolean skipMapWork() {
        return enabled && IrisPresence.LOADED && ShadowRenderingState.areShadowsCurrentlyBeingRendered();
    }

    /** True for a frame whose item draws as a map: a map id with map data, as the frame's renderer checks it. */
    public static boolean holdsDrawnMap(ItemFrame frame, ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        MapId id = frame.getFramedMapId(stack);
        return id != null && frame.level().getMapData(id) != null;
    }

    /**
     * True for an invisible frame whose only shadow-pass output would be its map: no frame model (it is
     * invisible), no name tag (the item has no custom name), no flame. The shadow pass skips it entirely.
     */
    public static boolean skipWholeFrame(ItemFrame frame) {
        if (!frame.isInvisible() || frame.displayFireAnimation()) {
            return false;
        }
        ItemStack stack = frame.getItem();
        return stack.getCustomName() == null && holdsDrawnMap(frame, stack);
    }

    public static String describe() {
        if (!enabled) {
            return "off (config)";
        }
        if (!IrisPresence.LOADED) {
            return "inactive (Iris is not loaded)";
        }
        return "on: Iris's shadow pass skips map state, map texture preparation and the map item model of item "
            + "frames, and invisible frames that hold only a map";
    }
}
