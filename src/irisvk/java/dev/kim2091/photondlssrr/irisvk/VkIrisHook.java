package dev.kim2091.photondlssrr.irisvk;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_ACCESS_2_MEMORY_READ_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_ACCESS_2_MEMORY_WRITE_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgVkRuntime;
import dev.kim2091.photondlssrr.iris.IrisPresence;
import dev.kim2091.photondlssrr.irisvk.mixin.VulkanCommandEncoderVkAccessor;
import dev.kim2091.photondlssrr.mixin.CompositePassAccessor;
import dev.kim2091.photondlssrr.rr.Jitter;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.vkrr.VkFrameRequest;
import dev.kim2091.photondlssrr.vkrr.VkRrDevice;
import dev.kim2091.photondlssrr.vkrr.VkRrFrame;
import dev.kim2091.photondlssrr.vkrr.VkRrRuntime;

import java.util.List;
import java.util.Set;

import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.RenderBackend;
import net.irisshaders.iris.gl.buffer.BuiltShaderStorageInfo;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.CompositePass;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.SystemTimeUniforms;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;

import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Entry point of Iris 1.12's composite hook. On Minecraft's OpenGL backend it hands the pass to
 * {@link GlIris112Hook}. On the Vulkan backend it is the glue to {@link VkRrRuntime}: finds the hooked
 * pass, checks the pack's guide buffers like the OpenGL path does, and records RR into Minecraft's
 * command buffer between two Iris synchronisation points, so Iris's own barrier tracking covers it.
 * Anything unexpected turns RR off with a status line; Iris keeps rendering.
 */
public final class VkIrisHook {
    private static Object lastRenderer;
    private static Object lastPipeline;
    private static List<String> passNames = List.of();
    private static boolean warnedLayout;
    private static boolean announced;
    private static Vec3 lastCamera;
    private static VulkanDevice lastDevice;
    private static VkRrDevice device;

    private VkIrisHook() {
    }

    /** Called at the start of every Iris composite pass, before its computes and draw, on either backend. */
    public static void beforePass(Object renderer, CompositePass type, List<?> passes, RenderTargets targets,
                                  IrisRenderingPipeline pipeline, Object pass) {
        if (type != CompositePass.COMPOSITE) {
            return;
        }
        RrRuntime rt = RrRuntime.get();
        RrSettings s = rt.settings();
        if (s == null || !s.enabled()) {
            return;
        }
        VkRrRuntime vrt = VkRrRuntime.get();
        try {
            if (!GraphicsBackend.isVulkan()) {
                GlIris112Hook.beforePass(renderer, passes, targets, pipeline, pass, s);
                return;
            }
            announce();
            rt.drainActionsVulkan();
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
                vrt.pipelineChanged();
            }
            int hook = passNames.indexOf(name);
            int guide = passNames.indexOf(s.guidePass());
            if (guide < 0 || guide > hook) {
                vrt.noFrame("off: no RR guide pass " + s.guidePass() + " before " + s.hookPass()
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
                vrt.noFrame("off: the pack has no RR guides (" + guides + ")");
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
                layoutProblem(vrt, "pass " + name + " has no buffer flip state (compute-only?)");
                return;
            }
            GpuTexture colorTexture = color.getTextureView(readsFromAlt.contains(0), false).texture();
            VulkanGpuTexture vkColor = (VulkanGpuTexture) colorTexture;
            if (colorTexture.getWidth(0) != outW || colorTexture.getHeight(0) != outH) {
                layoutProblem(vrt, "colortex0 is " + colorTexture.getWidth(0) + "x" + colorTexture.getHeight(0)
                    + ", its render target says " + outW + "x" + outH);
                return;
            }
            boolean hasHitDistance = motion.size() >= VkGuides.HIT_DISTANCE_BYTES;
            boolean hasChangeMask = motion.size() >= VkGuides.CHANGE_MASK_BYTES;
            String small = Iris112Parts.guideSizes(normalBuf, albedoBuf, motionBuf, handshakeBuf, renderW, renderH,
                hasChangeMask ? 4 : hasHitDistance ? 3 : 2, RrFrame.HANDSHAKE_BYTES);
            if (small != null) {
                layoutProblem(vrt, small);
                return;
            }

            VulkanCommandEncoder encoder = VulkanCommandBridge.encoder();
            if (((VulkanCommandEncoderVkAccessor) encoder).photonDlssRr$getCurrentRenderPass() != null) {
                layoutProblem(vrt, "a render pass is open when " + name + " starts");
                return;
            }

            Vec3 camera = Minecraft.getInstance().gameRenderer.mainCamera().position();
            if (lastCamera != null && camera.distanceTo(lastCamera) > VkGuides.TELEPORT_BLOCKS) {
                reset = true;
            }
            lastCamera = camera;

            VkRrFrame.Sources src = new VkRrFrame.Sources(vkColor.vkImage(), VulkanConst.toVk(colorTexture.getFormat()),
                outW, outH, vk(normalBuf), vk(albedoBuf), vk(motionBuf), vk(handshakeBuf), hasHitDistance,
                hasChangeMask);
            int frameCounter = SystemTimeUniforms.COUNTER.getAsInt();
            VkFrameRequest req = new VkFrameRequest(device(), src, outW, outH, renderW, renderH, normals.scaleX(),
                frameCounter, reset, Iris112Parts.cameraView());

            // Iris's pending clears land first, then one Iris barrier before and one after RR's commands.
            RenderBackend backend = Iris.getRenderBackend();
            if (backend instanceof VulkanRenderBackend vulkan) {
                vulkan.textures.flush();
            }
            backend.sync(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_MEMORY_READ_BIT_KHR,
                VK_ACCESS_2_MEMORY_WRITE_BIT_KHR);
            VkCommandBuffer cmd = VulkanCommandBridge.commandBuffer();
            if (vrt.runFrame(req, cmd)) {
                // Frame generation's depth and motion come from the same guide buffer, in the same frame.
                float jx = Jitter.current().x(frameCounter);
                float jy = Jitter.current().y(frameCounter);
                FgVkRuntime.get().onRrFrame(device(), cmd, vk(motionBuf), renderW, renderH, req.view(),
                    s.invertJitterX() ? -jx : jx, s.invertJitterY() ? -jy : jy, req.reset());
                backend.sync(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_MEMORY_READ_BIT_KHR,
                    VK_ACCESS_2_MEMORY_WRITE_BIT_KHR);
                backend.resetBindings();
            }
        } catch (ClassCastException | LinkageError e) {
            layoutProblem(vrt, String.valueOf(e));
        } catch (Throwable t) {
            RrLog.error("Iris Vulkan hook failed; RR stays off this frame", t);
            vrt.noFrame("off: Iris Vulkan hook error: " + t);
        }
    }

    /** Logs once what runs and what stays off on the Vulkan backend. */
    private static void announce() {
        if (announced) {
            return;
        }
        announced = true;
        RrStatus.set("Backend", "Vulkan (Iris " + IrisPresence.version() + "): DLSS-RR runs in Minecraft's own "
            + "device and command buffer; handshake (SSBO 10) on");
        RrStatus.set("Voxels", "off: voxel upload is not ported to the Vulkan backend yet (the pack keeps its shadow-pass "
            + "voxels; SSBO 0 is left alone)");
        RrStatus.set("Full-window depth", "off: not ported to the Vulkan backend yet");
    }

    private static VkRrDevice device() {
        VulkanDevice vd = VulkanCommandBridge.getDevice();
        if (vd != lastDevice || device == null) {
            if (device != null) {
                throw new IllegalStateException("Minecraft's Vulkan device changed");
            }
            lastDevice = vd;
            device = new VkRrDevice(vd.instance().vkInstance(), vd.vkDevice(), vd.graphicsQueue().vkQueue(),
                vd.graphicsQueue().queueFamilyIndex());
            RrStatus.set("Vulkan device", "Minecraft's: " + device.name() + ", graphics queue family "
                + device.queueFamily() + ", timestamp bits " + device.timestampValidBits());
        }
        return device;
    }

    private static long vk(ShaderStorageBuffer buffer) {
        GpuBuffer b = buffer.buffer();
        return ((VulkanGpuBuffer) b).vkBuffer();
    }

    private static void layoutProblem(VkRrRuntime vrt, String what) {
        if (!warnedLayout) {
            warnedLayout = true;
            RrLog.error("Iris layout not recognised: " + what + ". RR stays off; Iris " + IrisPresence.version()
                + ", built for " + IrisPresence.BUILT_FOR_1_12);
        }
        vrt.noFrame("off: Iris layout not recognised (" + what + ")");
    }
}
