package dev.kim2091.photondlssrr.rr;

/**
 * The world-to-view and view-to-clip matrices NGX gets with the specular hit distance. Inputs and
 * outputs are 4x4 matrices as 16 floats in OpenGL's column-major order, which is the row-major storage of
 * the transposed matrix and so matches NGX's "row major, left multiplication" convention.
 */
public final class RrMatrices {
    private RrMatrices() {
    }

    /**
     * World-to-view for a world whose origin is the anchor: modelView (scene space, the camera at the
     * origin) times a translation by (anchor - camera).
     */
    public static float[] worldToView(float[] modelView, double anchorX, double anchorY, double anchorZ,
                                      double cameraX, double cameraY, double cameraZ) {
        double dx = anchorX - cameraX;
        double dy = anchorY - cameraY;
        double dz = anchorZ - cameraZ;
        float[] out = modelView.clone();
        for (int r = 0; r < 4; r++) {
            out[12 + r] = (float) (modelView[r] * dx + modelView[4 + r] * dy + modelView[8 + r] * dz
                + modelView[12 + r]);
        }
        return out;
    }

    /** View-to-clip from the unjittered projection, with the clip-space Y row negated when flipY is set. */
    public static float[] viewToClip(float[] projection, boolean flipY) {
        float[] out = projection.clone();
        if (flipY) {
            for (int c = 0; c < 4; c++) {
                out[4 * c + 1] = -out[4 * c + 1];
            }
        }
        return out;
    }

    public static float[] transpose(float[] m) {
        float[] out = new float[16];
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                out[4 * r + c] = m[4 * c + r];
            }
        }
        return out;
    }

    /** Transforms the point (x, y, z, 1) by a column-major matrix. */
    public static float[] transform(float[] m, float x, float y, float z) {
        float[] out = new float[4];
        for (int r = 0; r < 4; r++) {
            out[r] = m[r] * x + m[4 + r] * y + m[8 + r] * z + m[12 + r];
        }
        return out;
    }
}
