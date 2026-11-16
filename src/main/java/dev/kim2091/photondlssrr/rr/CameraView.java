package dev.kim2091.photondlssrr.rr;

/**
 * The camera of one frame: Iris's gbufferModelView and unjittered gbufferProjection as column-major
 * float[16], and the camera's world position in blocks.
 */
public record CameraView(float[] modelView, float[] projection, double x, double y, double z) {
}
