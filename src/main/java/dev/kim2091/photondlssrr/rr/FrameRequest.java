package dev.kim2091.photondlssrr.rr;

/**
 * One frame handed over by the Iris hook: the GL objects RR reads and writes, the sizes, the pack's
 * render scale and the camera state. The colour texture is the side of colortex0 the hooked pass reads;
 * RR's output replaces it. hasHitDistance says the motion/depth buffer holds the specular hit distance
 * plane, hasChangeMask the changed-surface mask plane after it; view is null when Iris has not captured
 * the camera matrices.
 */
public record FrameRequest(int colorTexture, int outputWidth, int outputHeight, int renderWidth, int renderHeight,
                           float packScale, int normalBuffer, int albedoBuffer, int motionDepthBuffer,
                           int handshakeBuffer, int frameCounter, boolean reset, boolean hasHitDistance,
                           boolean hasChangeMask, CameraView view) {
    /** A frame without the changed-surface mask. */
    public FrameRequest(int colorTexture, int outputWidth, int outputHeight, int renderWidth, int renderHeight,
                        float packScale, int normalBuffer, int albedoBuffer, int motionDepthBuffer,
                        int handshakeBuffer, int frameCounter, boolean reset, boolean hasHitDistance,
                        CameraView view) {
        this(colorTexture, outputWidth, outputHeight, renderWidth, renderHeight, packScale, normalBuffer,
            albedoBuffer, motionDepthBuffer, handshakeBuffer, frameCounter, reset, hasHitDistance, false, view);
    }
}
