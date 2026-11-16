package dev.kim2091.photondlssrr.map;

import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.util.ARGB;
import net.minecraft.world.level.material.MapColor;

import org.lwjgl.system.MemoryUtil;

/**
 * Writes a map's colours into its 128x128 RGBA image, with the same pixels as
 * {@code MapTextureManager.MapInstance.updateTextureIfNeeded}: each packed colour id goes through
 * {@link MapColor#getColorFromPackedId} and {@link ARGB#toABGR}, which this class looks up in a 256-entry
 * table instead of computing per pixel.
 */
public final class MapPixels {
    public static final int SIZE = 128;
    private static final int PIXELS = SIZE * SIZE;

    private static int[] table;

    private MapPixels() {
    }

    /** The ABGR pixel for each packed map colour id, as vanilla writes it. */
    static int[] table() {
        int[] t = table;
        if (t == null) {
            t = new int[256];
            for (int id = 0; id < 256; id++) {
                t[id] = ARGB.toABGR(MapColor.getColorFromPackedId(id));
            }
            table = t;
        }
        return t;
    }

    /**
     * Writes {@code colors} into {@code image}. False, with the image untouched, when the image is not a
     * 128x128 RGBA image or the colours are too few; the caller then runs the vanilla loop.
     */
    public static boolean write(NativeImage image, byte[] colors) {
        if (image == null || colors == null || colors.length < PIXELS || image.format() != NativeImage.Format.RGBA
            || image.getWidth() != SIZE || image.getHeight() != SIZE) {
            return false;
        }
        long base = image.getPointer();
        if (base == 0L) {
            return false;
        }
        int[] t = table();
        for (int i = 0; i < PIXELS; i++) {
            MemoryUtil.memPutInt(base + ((long) i << 2), t[colors[i] & 0xFF]);
        }
        return true;
    }
}
