package dev.kim2091.photondlssrr.irisvk;

import dev.kim2091.photondlssrr.rr.Jitter;

import java.util.List;

import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;

/**
 * The pack's RR buffer contract as the Iris 1.12 hook checks it; the same rules as the OpenGL path's
 * IrisHook (bufferObject 2 and 3 relative with 8 bytes per pixel, 9 relative with 8 or more, all at one
 * scale, 10 fixed with 16 or 32 bytes, its size naming the pack's jitter, rr/Jitter). Buffer 9 holds the
 * specular hit distance as its third plane when it has 12 or more bytes per pixel, and the changed-surface
 * mask as its fourth with 16 or more.
 */
final class VkGuides {
    static final int NORMAL_BUFFER = 2;
    static final int ALBEDO_BUFFER = 3;
    static final int MOTION_DEPTH_BUFFER = 9;
    static final int HANDSHAKE_BUFFER = 10;
    static final int GUIDE_BYTES = 8;
    static final int HIT_DISTANCE_BYTES = 12;
    static final int CHANGE_MASK_BYTES = 16;
    static final double TELEPORT_BLOCKS = 16.0;

    private VkGuides() {
    }

    /** Why the buffers do not fit the contract, or null when they do. */
    static String check(BuiltShaderStorageInfo normals, BuiltShaderStorageInfo albedo, BuiltShaderStorageInfo motion,
                        BuiltShaderStorageInfo handshake) {
        if (normals == null) {
            return "buffer " + NORMAL_BUFFER + " missing";
        }
        if (albedo == null || motion == null) {
            return "buffer " + (albedo == null ? ALBEDO_BUFFER : MOTION_DEPTH_BUFFER) + " missing";
        }
        for (BuiltShaderStorageInfo i : List.of(normals, albedo, motion)) {
            boolean sizeOk = i == motion ? i.size() >= GUIDE_BYTES : i.size() == GUIDE_BYTES;
            if (!i.relative() || !sizeOk || i.scaleX() != normals.scaleX() || i.scaleY() != normals.scaleY()) {
                return "buffers 2 and 3 must be relative with 8 bytes per pixel, buffer 9 with 8 or more, "
                    + "all at one scale";
            }
        }
        if (normals.scaleX() <= 0.0f || normals.scaleX() > 1.0f || normals.scaleY() <= 0.0f
            || normals.scaleY() > 1.0f) {
            return "render scale " + normals.scaleX() + "x" + normals.scaleY() + " is outside (0, 1]";
        }
        if (handshake == null || handshake.relative()) {
            return "buffer " + HANDSHAKE_BUFFER + " must be a fixed buffer of 16 or 32 bytes";
        }
        if (Jitter.forHandshakeBytes(handshake.size()) == null) {
            return Jitter.unknownSize(handshake.size());
        }
        return null;
    }
}
