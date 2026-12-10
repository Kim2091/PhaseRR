package dev.kim2091.photondlssrr.irisvk;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlTexture;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.iris.HookWatch;
import dev.kim2091.photondlssrr.iris.IrisPresence;
import dev.kim2091.photondlssrr.iris.WindowDepth;
import dev.kim2091.photondlssrr.mixin.CompositePassAccessor;
import dev.kim2091.photondlssrr.rr.FrameRequest;
import dev.kim2091.photondlssrr.rr.Jitter;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.util.List;
import java.util.Set;

import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

/**
 * Glue between Iris 1.12's composite renderer on Minecraft's OpenGL backend and {@link RrRuntime}, the
 * OpenGL interop path that Iris 1.11.7 also uses. It reads the GL names of colortex0 and of the pack's
 * storage buffers from Minecraft's OpenGL backend objects ({@link GlTexture#glId()},
 * {@link GlBuffer#handle()}) that Iris 1.12 holds them in, checks the same buffer contract, and hands
 * the frame over with the GL context current. Anything unexpected turns RR off with a status line; Iris
 * keeps rendering.
 */
final class GlIris112Hook {
    private static Object lastRenderer;
    private static Object lastPipeline;
    private static List<String> passNames = List.of();
    private static boolean warnedLayout;
    private static boolean announced;
    private static Vec3 lastCamera;

    private GlIris112Hook() {
    }

    /** Called at the start of every Iris composite pass of type COMPOSITE, with the mod enabled. */
    static void beforePass(Object renderer, List<?> passes, RenderTargets targets, IrisRenderingPipeline pipeline,
                           Object pass, RrSettings s) {
        RrRuntime rt = RrRuntime.get();
        HookWatch.hookRan();
        announce();
        try {
            boolean reset = false;
            if (renderer != lastRenderer) {
                lastRenderer = renderer;
                passNames = Iris112Parts.names(passes);
                RrStatus.set("Iris composite passes", String.join(" ", passNames));
                reset = true;
            }
            String name = Iris112Parts.name(pass);
            if (!s.hookPass().equals(name)) {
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

            ShaderStorageBufferHolder holder = pipeline.getStorageBuffers();
            ShaderStorageBuffer normalBuf = Iris112Parts.buffer(holder, VkGuides.NORMAL_BUFFER);
            ShaderStorageBuffer albedoBuf = Iris112Parts.buffer(holder, VkGuides.ALBEDO_BUFFER);
            ShaderStorageBuffer motionBuf = Iris112Parts.buffer(holder, VkGuides.MOTION_DEPTH_BUFFER);
            ShaderStorageBuffer handshakeBuf = Iris112Parts.buffer(holder, VkGuides.HANDSHAKE_BUFFER);
            BuiltShaderStorageInfo normals = Iris112Parts.info(normalBuf);
            BuiltShaderStorageInfo motion = Iris112Parts.info(motionBuf);
            String guides = VkGuides.check(normals, Iris112Parts.info(albedoBuf), motion,
                Iris112Parts.info(handshakeBuf));
            if (guides != null) {
                rt.noFrame("off: the pack has no RR guides (" + guides + ")");
                return;
            }
            Jitter.use(Jitter.forHandshakeBytes(Iris112Parts.info(handshakeBuf).size()));

            RenderTarget color = targets.get(0);
            int outW = color.getWidth();
            int outH = color.getHeight();
            // Iris sizes relative buffers as (long) (width * scale) in float.
            int renderW = (int) (long) ((float) outW * normals.scaleX());
            int renderH = (int) (long) ((float) outH * normals.scaleY());
            Set<Integer> readsFromAlt = ((CompositePassAccessor) passes.get(hook)).photonDlssRr$getStageReadsFromAlt();
            if (readsFromAlt == null) {
                layoutProblem(rt, "pass " + name + " has no buffer flip state (compute-only?)");
                return;
            }
            GpuTexture colorTexture = color.getTextureView(readsFromAlt.contains(0), false).texture();
            if (!(colorTexture instanceof GlTexture glColor)) {
                layoutProblem(rt, "colortex0 is not an OpenGL texture (" + colorTexture + ")");
                return;
            }
            if (colorTexture.getWidth(0) != outW || colorTexture.getHeight(0) != outH) {
                layoutProblem(rt, "colortex0 is " + colorTexture.getWidth(0) + "x" + colorTexture.getHeight(0)
                    + ", its render target says " + outW + "x" + outH);
                return;
            }
            boolean hasHitDistance = motion.size() >= VkGuides.HIT_DISTANCE_BYTES;
            boolean hasChangeMask = motion.size() >= VkGuides.CHANGE_MASK_BYTES;
            String small = Iris112Parts.guideSizes(normalBuf, albedoBuf, motionBuf, handshakeBuf, renderW, renderH,
                hasChangeMask ? 4 : hasHitDistance ? 3 : 2, RrFrame.HANDSHAKE_BYTES);
            if (small != null) {
                layoutProblem(rt, small);
                return;
            }
            int normalId = gl(normalBuf);
            int albedoId = gl(albedoBuf);
            int motionId = gl(motionBuf);
            int handshakeId = gl(handshakeBuf);
            if (normalId == 0 || albedoId == 0 || motionId == 0 || handshakeId == 0) {
                layoutProblem(rt, "a guide buffer is not an OpenGL buffer");
                return;
            }

            Vec3 camera = Minecraft.getInstance().gameRenderer.mainCamera().position();
            if (lastCamera != null && camera.distanceTo(lastCamera) > VkGuides.TELEPORT_BLOCKS) {
                reset = true;
            }
            lastCamera = camera;

            int frameCounter = SystemTimeUniforms.COUNTER.getAsInt();
            WindowDepth.arm(renderW, renderH, outW, outH, frameCounter);
            rt.runFrame(new FrameRequest(glColor.glId(), outW, outH, renderW, renderH, normals.scaleX(), normalId,
                albedoId, motionId, handshakeId, frameCounter, reset, hasHitDistance, hasChangeMask,
                Iris112Parts.cameraView()));
        } catch (ClassCastException | LinkageError e) {
            layoutProblem(rt, String.valueOf(e));
        } catch (Throwable t) {
            RrLog.error("Iris 1.12 OpenGL hook failed; RR stays off this frame", t);
            rt.noFrame("off: Iris hook error: " + t);
        }
    }

    /** Logs once which path runs and what stays off with Iris 1.12 on OpenGL. */
    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        RrStatus.set("Backend", "OpenGL (Iris " + IrisPresence.version() + "): DLSS-RR runs through the OpenGL "
            + "interop path (own Vulkan device, shared images and semaphores); handshake (SSBO 10) on");
        RrStatus.set("Voxels", "off: voxel upload is not ported to Iris 1.12 yet (the pack keeps its shadow-pass "
            + "voxels; SSBO 0 is left alone)");
    }

    private static int gl(ShaderStorageBuffer buffer) {
        GpuBuffer b = buffer.buffer();
        return b instanceof GlBuffer glb ? glb.handle() : 0;
    }

    private static void layoutProblem(RrRuntime rt, String what) {
        if (!warnedLayout) {
            warnedLayout = true;
            RrLog.error("Iris layout not recognised: " + what + ". RR stays off; Iris " + IrisPresence.version()
                + " on OpenGL, built for " + IrisPresence.BUILT_FOR_1_12);
        }
        rt.noFrame("off: Iris layout not recognised (" + what + ")");
    }
}
