package dev.kim2091.photondlssrr.voxel;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

import java.util.Arrays;

import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/**
 * The texture tiles the encoded cells refer to: one entry per baked quad, holding the UV of its first
 * corner and the mean of its four corners (the shadow pass's vUv and mc_midTexCoord).
 */
final class AppearanceTable {
    static final int MAX = (1 << 17) - 1;

    private final Reference2IntOpenHashMap<BakedQuad> index = new Reference2IntOpenHashMap<>();
    private float[] looks = new float[4 * 1024];
    private int count;

    AppearanceTable() {
        index.defaultReturnValue(-1);
    }

    /** The quad's entry, added when new; -1 when the table is full. */
    int indexOf(BakedQuad quad) {
        int i = index.getInt(quad);
        if (i >= 0) {
            return i;
        }
        if (count >= MAX) {
            return -1;
        }
        if (4 * (count + 1) > looks.length) {
            looks = Arrays.copyOf(looks, looks.length * 2);
        }
        float midU = 0.0f;
        float midV = 0.0f;
        for (int v = 0; v < 4; ++v) {
            midU += UVPair.unpackU(quad.packedUV(v));
            midV += UVPair.unpackV(quad.packedUV(v));
        }
        looks[4 * count] = UVPair.unpackU(quad.packedUV(0));
        looks[4 * count + 1] = UVPair.unpackV(quad.packedUV(0));
        looks[4 * count + 2] = midU * 0.25f;
        looks[4 * count + 3] = midV * 0.25f;
        index.put(quad, count);
        return count++;
    }

    float[] looks() {
        return looks;
    }

    int count() {
        return count;
    }

    void clear() {
        index.clear();
        count = 0;
    }
}
