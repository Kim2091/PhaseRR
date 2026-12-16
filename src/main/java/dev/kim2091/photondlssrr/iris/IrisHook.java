package dev.kim2091.photondlssrr.iris;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.mixin.CompositePassAccessor;
import dev.kim2091.photondlssrr.mixin.IrisRenderingPipelineAccessor;
import dev.kim2091.photondlssrr.mixin.ShaderStorageBufferAccessor;
import dev.kim2091.photondlssrr.mixin.ShaderStorageBufferHolderAccessor;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.FrameRequest;
import dev.kim2091.photondlssrr.rr.Jitter;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.CompositePass;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import org.joml.Matrix4fc;
import org.joml.Vector3d;

/**
 * Glue between Iris's composite renderer and {@link RrRuntime}: finds the hooked pass, checks the pack's
 * guide buffers (bufferObject 2 and 3 relative with 8 bytes per pixel, 9 relative with 8 or more, 10
 * fixed with 16 or 32 bytes, its size naming the pack's jitter sequence, {@link Jitter}) and hands the
 * frame over. Buffer 9 holds the specular hit distance as its third
 * plane when it has 12 or more bytes per pixel, and the changed-surface mask as its fourth with 16 or more. Anything unexpected turns RR off with a status line; Iris keeps rendering.
 */
public final class IrisHook {
    static final int NORMAL_BUFFER = 2;
    static final int ALBEDO_BUFFER = 3;
    static final int MOTION_DEPTH_BUFFER = 9;
    static final int HANDSHAKE_BUFFER = 10;
    static final int GUIDE_BYTES = 8;
    static final int HIT_DISTANCE_BYTES = 12;
    static final int CHANGE_MASK_BYTES = 16;
    static final double TELEPORT_BLOCKS = 16.0;

    private static Object lastRenderer;
    private static Object lastPipeline;
    private static List<String> passNames = List.of();
    private static boolean warnedLayout;
    private static Vec3 lastCamera;

    private IrisHook() {
    }

    /** Called before every Iris composite pass, inside its debug group. */
    public static void beforePass(Object renderer, CompositePass type, List<?> passes, RenderTargets targets,
                                  WorldRenderingPipeline pipeline, String name) {
        if (type != CompositePass.COMPOSITE) {
            return;
        }
        RrRuntime rt = RrRuntime.get();
        RrSettings s = rt.settings();
        if (s == null || !s.enabled()) {
            return;
        }
        HookWatch.hookRan();
        try {
            boolean reset = false;
            if (renderer != lastRenderer) {
                lastRenderer = renderer;
                passNames = names(passes);
                RrStatus.set("Iris composite passes", String.join(" ", passNames));
                reset = true;
            }
            if (!name.equals(s.hookPass())) {
                return;
            }
            if (pipeline != lastPipeline) {
                lastPipeline = pipeline;
                reset = true;
                rt.pipelineChanged();
            }
            int hook = passNames.indexOf(name);
            int guide = passNames.indexOf(s.guidePass());
            if (guide < 0 || guide > hook) {
                rt.noFrame("off: no RR guide pass " + s.guidePass() + " before " + s.hookPass()
                    + " (DLSS-RR is off in the pack, or this dimension has no RR)");
                return;
            }

            if (!(pipeline instanceof IrisRenderingPipelineAccessor pa)) {
                layoutProblem(rt, "the Iris pipeline accessor did not apply");
                return;
            }
            ShaderStorageBufferHolder holder = pa.photonDlssRr$getShaderStorageBufferHolder();
            ShaderStorageBuffer[] buffers = holder == null ? null
                : ((ShaderStorageBufferHolderAccessor) holder).photonDlssRr$getBuffers();
            BuiltShaderStorageInfo normals = info(buffers, NORMAL_BUFFER);
            BuiltShaderStorageInfo albedo = info(buffers, ALBEDO_BUFFER);
            BuiltShaderStorageInfo motion = info(buffers, MOTION_DEPTH_BUFFER);
            BuiltShaderStorageInfo handshake = info(buffers, HANDSHAKE_BUFFER);
            String guides = checkGuides(normals, albedo, motion, handshake);
            if (guides != null) {
                rt.noFrame("off: the pack has no RR guides (" + guides + ")");
                return;
            }
            Jitter.use(Jitter.forHandshakeBytes(handshake.size()));

            RenderTarget color = targets.get(0);
            int outW = color.getWidth();
            int outH = color.getHeight();
            // Iris sizes relative buffers as (long) (width * scale) in float.
            int renderW = (int) (long) ((float) outW * normals.scaleX());
            int renderH = (int) (long) ((float) outH * normals.scaleY());
            Set<Integer> readsFromAlt =
                ((CompositePassAccessor) passes.get(hook)).photonDlssRr$getStageReadsFromAlt();
            if (readsFromAlt == null) {
                layoutProblem(rt, "pass " + name + " has no buffer flip state (compute-only?)");
                return;
            }
            int colorTexture = readsFromAlt.contains(0) ? color.getAltTexture() : color.getMainTexture();

            Vec3 camera = Minecraft.getInstance().gameRenderer.mainCamera().position();
            if (lastCamera != null && camera.distanceTo(lastCamera) > TELEPORT_BLOCKS) {
                reset = true;
            }
            lastCamera = camera;

            WindowDepth.arm(renderW, renderH, outW, outH, SystemTimeUniforms.COUNTER.getAsInt());
            rt.runFrame(new FrameRequest(colorTexture, outW, outH, renderW, renderH, normals.scaleX(),
                buffers[NORMAL_BUFFER].getId(), buffers[ALBEDO_BUFFER].getId(), buffers[MOTION_DEPTH_BUFFER].getId(),
                buffers[HANDSHAKE_BUFFER].getId(), SystemTimeUniforms.COUNTER.getAsInt(), reset,
                motion.size() >= HIT_DISTANCE_BYTES, motion.size() >= CHANGE_MASK_BYTES, cameraView()));
        } catch (ClassCastException | LinkageError e) {
            layoutProblem(rt, String.valueOf(e));
        } catch (Throwable t) {
            RrLog.error("Iris hook failed; RR stays off this frame", t);
            rt.noFrame("off: Iris hook error: " + t);
        }
    }

    private static void layoutProblem(RrRuntime rt, String what) {
        if (!warnedLayout) {
            warnedLayout = true;
            RrLog.error("Iris layout not recognised: " + what + ". RR stays off; Iris " + IrisPresence.version()
                + ", built for " + IrisPresence.BUILT_FOR);
        }
        rt.noFrame("off: Iris layout not recognised (" + what + ")");
    }

    private static List<String> names(List<?> passes) {
        List<String> out = new ArrayList<>(passes.size());
        for (Object p : passes) {
            out.add(((CompositePassAccessor) p).photonDlssRr$getName());
        }
        return out;
    }

    /** Iris's captured gbufferModelView and gbufferProjection with the camera position, or null. */
    private static CameraView cameraView() {
        Matrix4fc modelView = CapturedRenderingState.INSTANCE.getGbufferModelView();
        Matrix4fc projection = CapturedRenderingState.INSTANCE.getGbufferProjection();
        if (modelView == null || projection == null) {
            return null;
        }
        Vector3d camera = CameraUniforms.getUnshiftedCameraPosition();
        return new CameraView(modelView.get(new float[16]), projection.get(new float[16]), camera.x, camera.y,
            camera.z);
    }

    private static BuiltShaderStorageInfo info(ShaderStorageBuffer[] buffers, int index) {
        if (buffers == null || index >= buffers.length || buffers[index] == null) {
            return null;
        }
        return ((ShaderStorageBufferAccessor) buffers[index]).photonDlssRr$getInfo();
    }

    private static String checkGuides(BuiltShaderStorageInfo normals, BuiltShaderStorageInfo albedo,
                                      BuiltShaderStorageInfo motion, BuiltShaderStorageInfo handshake) {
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
