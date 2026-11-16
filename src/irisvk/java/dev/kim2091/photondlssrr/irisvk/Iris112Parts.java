package dev.kim2091.photondlssrr.irisvk;

import dev.kim2091.photondlssrr.mixin.CompositePassAccessor;
import dev.kim2091.photondlssrr.mixin.ShaderStorageBufferAccessor;
import dev.kim2091.photondlssrr.rr.CameraView;

import java.util.ArrayList;
import java.util.List;

import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.CapturedRenderingState;

import org.joml.Matrix4fc;
import org.joml.Vector3d;

/** Reads Iris 1.12's composite passes, storage buffers and camera state; shared by the OpenGL and Vulkan hooks. */
final class Iris112Parts {
    private Iris112Parts() {
    }

    static String name(Object pass) {
        return ((CompositePassAccessor) pass).photonDlssRr$getName();
    }

    static List<String> names(List<?> passes) {
        List<String> out = new ArrayList<>(passes.size());
        for (Object p : passes) {
            out.add(name(p));
        }
        return out;
    }

    /** The pack's bufferObject at index, or null when the pack does not declare it. */
    static ShaderStorageBuffer buffer(ShaderStorageBufferHolder holder, int index) {
        if (holder == null) {
            return null;
        }
        try {
            return holder.getBuffer(index);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return null;
        }
    }

    static BuiltShaderStorageInfo info(ShaderStorageBuffer buffer) {
        return buffer == null ? null : ((ShaderStorageBufferAccessor) (Object) buffer).photonDlssRr$getInfo();
    }

    /** Why a buffer is smaller than RR reads, or null. */
    static String tooSmall(ShaderStorageBuffer buffer, long need, String index) {
        long have = buffer.getSize();
        return have < need ? "buffer " + index + " has " + have + " bytes, RR reads " + need : null;
    }

    /** The size problem of the guide and handshake buffers at this render size, or null. */
    static String guideSizes(ShaderStorageBuffer normals, ShaderStorageBuffer albedo, ShaderStorageBuffer motion,
                             ShaderStorageBuffer handshake, int renderW, int renderH, boolean hasHitDistance,
                             int handshakeBytes) {
        long plane = 4L * renderW * renderH;
        return first(tooSmall(normals, 2 * plane, "2"), tooSmall(albedo, 2 * plane, "3"),
            tooSmall(motion, (hasHitDistance ? 3 : 2) * plane, "9"), tooSmall(handshake, handshakeBytes, "10"));
    }

    static String first(String... values) {
        for (String v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** Iris's captured gbufferModelView and gbufferProjection with the camera position, or null. */
    static CameraView cameraView() {
        Matrix4fc modelView = CapturedRenderingState.INSTANCE.getGbufferModelView();
        Matrix4fc projection = CapturedRenderingState.INSTANCE.getGbufferProjection();
        if (modelView == null || projection == null) {
            return null;
        }
        Vector3d camera = CameraUniforms.getUnshiftedCameraPosition();
        return new CameraView(modelView.get(new float[16]), projection.get(new float[16]), camera.x, camera.y,
            camera.z);
    }
}
