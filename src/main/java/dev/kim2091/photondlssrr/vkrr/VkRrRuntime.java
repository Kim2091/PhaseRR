package dev.kim2091.photondlssrr.vkrr;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrMode;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.Jitter;
import dev.kim2091.photondlssrr.rr.PresetChoice;
import dev.kim2091.photondlssrr.rr.RrFrame;
import dev.kim2091.photondlssrr.rr.RrMatrices;
import dev.kim2091.photondlssrr.rr.RrRuntime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * DLSS-RR on Minecraft's Vulkan backend: NGX runs on Minecraft's own device and records into the command
 * buffer the frame is recorded in. The per-frame parameters (mode, jitter, matrices, hit distance, world
 * anchor, resets) follow {@link RrRuntime#runFrame} for the OpenGL backend. Every entry point catches all
 * errors, so a failure turns RR off, never the game. Render thread only.
 */
public final class VkRrRuntime {
    private static final VkRrRuntime INSTANCE = new VkRrRuntime();

    private VkRrDevice device;
    private Ngx ngx;
    private boolean ngxReady;
    private String ngxProblem;
    private VkRrFrame frame;
    private final PresetChoice presets = new PresetChoice();
    /** A frame that failed while recording; the command buffer still refers to it until it is submitted. */
    private VkRrFrame retired;
    private double[] anchor;
    private String frameFailure;
    private int[] failedSize;
    private boolean bypassedLastFrame;
    private long lastFrameNanos;
    private long lastStatusNanos;
    private long lastTimingLogNanos;
    private RrSettings ngxSettings;

    private VkRrRuntime() {
    }

    public static VkRrRuntime get() {
        return INSTANCE;
    }

    /** Whether NGX is initialised on Minecraft's Vulkan device. */
    public boolean isReady() {
        return ngxReady;
    }

    /** The live frame, or null. For the harness. */
    public VkRrFrame liveFrame() {
        return frame;
    }

    /**
     * Records DLSS-RR on one frame of the shaderpack into cmd. Returns true when RR's output and the
     * handshake are recorded; on false nothing was recorded and the pack shows its fallback.
     */
    public boolean runFrame(VkFrameRequest req, VkCommandBuffer cmd) {
        RrSettings s = RrRuntime.get().settings();
        if (s == null || !s.enabled()) {
            return false;
        }
        long now = System.nanoTime();
        float frameTimeMs = lastFrameNanos == 0 ? 16.6f : (float) ((now - lastFrameNanos) / 1.0e6);
        lastFrameNanos = now;
        try {
            closeRetired();
            int[] size = {req.outputWidth(), req.outputHeight(), req.renderWidth(), req.renderHeight()};
            if (frameFailure != null && !Arrays.equals(size, failedSize)) {
                RrLog.info("Frame size changed; retrying DLSS-RR after the last error");
                frameFailure = null;
            }
            if (frameFailure != null) {
                return off("off after an error (reload the shaderpack or resize the window to retry): " + frameFailure);
            }
            RrMode packMode = RrMode.closestTo(req.packScale());
            RrMode mode = s.mode() == RrMode.AUTO ? packMode : s.mode();
            RrStatus.setIfChanged("RR pack scale", String.format(Locale.ROOT, "%.3f (%s), render %dx%d of %dx%d",
                req.packScale(), packMode, req.renderWidth(), req.renderHeight(), req.outputWidth(),
                req.outputHeight()));
            if (Math.abs(mode.scale - req.packScale()) > 0.01f) {
                RrStatus.setIfChanged("RR mode", "WARNING: RR mode " + mode + " (scale " + mode.scale
                    + ") does not match the pack's DLSS-RR mode (scale " + req.packScale()
                    + "); set the mod's RR mode to Auto or match the pack");
            } else {
                RrStatus.setIfChanged("RR mode", mode + (s.mode() == RrMode.AUTO ? " (auto, from the pack)" : ""));
            }
            if (s.bypass()) {
                bypassedLastFrame = true;
                return off("bypassed: the pack shows its fallback (bilinear upscale, red corner marker)");
            }
            if (!ensureNgx(s, req.device())) {
                return off("off: " + RrStatus.get("NGX"));
            }
            VkRrFrame.Sources src = req.sources();
            if (!device.canBlit(src.colorFormat())) {
                return off("off: colortex0's Vulkan format " + src.colorFormat() + " cannot be blit");
            }

            boolean reset = req.reset() || RrRuntime.get().takeResetRequest() || bypassedLastFrame;
            bypassedLastFrame = false;
            if (frame == null || frame.renderWidth != req.renderWidth() || frame.renderHeight != req.renderHeight()
                || frame.outputWidth != req.outputWidth() || frame.outputHeight != req.outputHeight()
                || frame.mode != mode.ngx || presets.changed(s.preset())) {
                closeFrame();
                frame = new VkRrFrame(device, ngx, req.renderWidth(), req.renderHeight(), req.outputWidth(),
                    req.outputHeight(), mode.ngx, presets.toTry(s.preset()));
                presets.created(s.preset(), frame.preset, frame.presetFallback);
                reset = true;
                describeFrame(mode);
            }

            boolean useHitDistance = src.hasHitDistance() && s.specularHitDistance() && req.view() != null;
            float[] worldToView = null;
            float[] viewToClip = null;
            if (useHitDistance) {
                CameraView v = req.view();
                if (anchor == null || reset || distance(anchor, v) > RrRuntime.ANCHOR_RANGE_BLOCKS) {
                    if (anchor != null && !reset) {
                        RrLog.info("World anchor moved to the camera; RR history resets");
                    }
                    anchor = new double[] {v.x(), v.y(), v.z()};
                    reset = true;
                }
                worldToView = RrMatrices.worldToView(v.modelView(), anchor[0], anchor[1], anchor[2], v.x(), v.y(),
                    v.z());
                viewToClip = RrMatrices.viewToClip(v.projection(), s.flipClipY());
                if (s.transposeMatrices()) {
                    worldToView = RrMatrices.transpose(worldToView);
                    viewToClip = RrMatrices.transpose(viewToClip);
                }
            }
            RrStatus.setIfChanged("Hit distance", useHitDistance ? "yes"
                : !src.hasHitDistance() ? "no (the pack's SSBO 9 has no hit distance plane; it needs 12 or more bytes per pixel)"
                : !s.specularHitDistance() ? "no (off in the config)"
                : "no (Iris has not captured the camera matrices)");

            Jitter.Scheme jitter = Jitter.current();
            float jx = jitter.x(req.frameCounter());
            float jy = jitter.y(req.frameCounter());
            boolean useChangeMask = src.hasChangeMask() && s.changeMask() && ngx.supportsChangeMask();
            RrStatus.setIfChanged("Changed-surface mask",
                RrRuntime.changeMaskStatus(src.hasChangeMask(), s, ngx, useChangeMask));
            if (src.hasChangeMask() && !useChangeMask) {
                src = new VkRrFrame.Sources(src.colorImage(), src.colorFormat(), src.colorWidth(), src.colorHeight(),
                    src.normalBuffer(), src.albedoBuffer(), src.motionDepthBuffer(), src.handshakeBuffer(),
                    src.hasHitDistance(), false);
            }
            frame.record(cmd, src, new RrFrame.Params(req.frameCounter(), jx, jy, reset, frameTimeMs,
                worldToView, viewToClip), s.invertJitterX(), s.invertJitterY());
            ngx.drainLog();
            RrStatus.setIfChanged("RR", "running (Vulkan backend, in Minecraft's command buffer)");
            reportTiming(now);
            return true;
        } catch (Throwable t) {
            frameFailure = String.valueOf(t);
            failedSize = new int[] {req.outputWidth(), req.outputHeight(), req.renderWidth(), req.renderHeight()};
            RrLog.error("DLSS-RR on a real frame failed (Vulkan backend); the pack's fallback is shown", t);
            if (ngx != null) {
                ngx.drainLog();
            }
            // Commands that use the frame may already be in the command buffer: free it next frame.
            anchor = null;
            retired = frame;
            frame = null;
            RrStatus.set("RR", "FAIL: " + t);
            return false;
        }
    }

    /** Called by the hook when the shaderpack pipeline changes; an error from the last one is retried. */
    public void pipelineChanged() {
        if (frameFailure != null) {
            RrLog.info("Shaderpack pipeline changed; retrying DLSS-RR after the last error");
            frameFailure = null;
        }
    }

    /** Called by the hook when no RR frame can run; frees the RR images if there are any. */
    public void noFrame(String reason) {
        closeRetired();
        if (frame != null) {
            RrLog.info("Releasing DLSS-RR resources: " + reason);
            closeFrame();
        }
        RrStatus.setIfChanged("RR", reason);
    }

    private boolean ensureNgx(RrSettings s, VkRrDevice dev) {
        if (ngxReady) {
            if (dev != device) {
                throw new IllegalStateException("the Vulkan device changed after NGX was initialised on it");
            }
            if (ngxSettings != null && (!ngxSettings.dllDir().equals(s.dllDir())
                || ngxSettings.ngxVerboseLog() != s.ngxVerboseLog())) {
                RrStatus.setIfChanged("NGX settings", "the DLL folder or NGX log setting changed; restart the game "
                    + "to apply it on the Vulkan backend");
            }
            return true;
        }
        if (ngxProblem != null) {
            return false;
        }
        device = dev;
        ngx = VkNgxBoot.shim();
        if (ngx == null) {
            return fail("shim not loaded: " + VkNgxBoot.shimProblem());
        }
        String problem = VkNgxBoot.deviceProblem();
        if (problem != null) {
            return fail(problem);
        }
        if (Ngx.findRrLibrary(s.dllDir()) == null) {
            // Not sticky: the DLL may be copied in while the game runs.
            RrStatus.setIfChanged("NGX", Ngx.RR_DLL_NAME + " is missing from " + s.dllDir().toAbsolutePath());
            return false;
        }
        try {
            Path logDir = s.logDir();
            Files.createDirectories(logDir);
            ngx.init(dev.instance().address(), dev.physicalDevice().address(), dev.device().address(),
                dev.vkGetInstanceProcAddr(), dev.vkGetDeviceProcAddr(), s.dllDir(), logDir, s.ngxVerboseLog());
            Ngx.Capability cap = ngx.query();
            RrStatus.set("NGX", String.format(Locale.ROOT,
                "initialised on Minecraft's Vulkan device (%s); RR available=%s, needs updated driver=%s (min %d.%d), "
                    + "feature init result 0x%x", dev.name(), cap.available(), cap.needsUpdatedDriver(),
                cap.minDriverMajor(), cap.minDriverMinor(), cap.featureInitResult()));
            if (!cap.available()) {
                ngx.shutdown();
                ngxProblem = "RR is not available";
                return false;
            }
            ngxSettings = s;
            ngxReady = true;
            return true;
        } catch (Throwable t) {
            RrLog.error("NGX init on Minecraft's Vulkan device failed", t);
            ngx.drainLog();
            return fail("FAIL: " + t.getMessage());
        }
    }

    private boolean fail(String problem) {
        ngxProblem = problem;
        RrStatus.set("NGX", problem);
        return false;
    }

    private boolean off(String reason) {
        RrStatus.setIfChanged("RR", reason);
        return false;
    }

    private static double distance(double[] a, CameraView v) {
        double dx = v.x() - a[0];
        double dy = v.y() - a[1];
        double dz = v.z() - a[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private void describeFrame(RrMode mode) {
        String range;
        try {
            int[] r = ngx.optimalRange(mode.ngx, frame.outputWidth, frame.outputHeight);
            boolean inside = frame.renderWidth >= r[2] && frame.renderWidth <= r[4] && frame.renderHeight >= r[3]
                && frame.renderHeight <= r[5];
            range = String.format(Locale.ROOT, "; NGX optimal %dx%d, accepted %dx%d to %dx%d%s", r[0], r[1], r[2],
                r[3], r[4], r[5], inside ? "" : " (WARNING: the render size is outside this range)");
        } catch (RuntimeException e) {
            range = "; NGX optimal settings query failed: " + e.getMessage();
        }
        long ngxBytes = 0;
        try {
            ngxBytes = ngx.vramBytes();
        } catch (RuntimeException ignored) {
        }
        RrStatus.set("RR feature", String.format(Locale.ROOT,
            "%s, render %dx%d -> output %dx%d, preset %s%s; VRAM: NGX %s, RR images %.1f MB (Vulkan backend)",
            mode, frame.renderWidth, frame.renderHeight, frame.outputWidth, frame.outputHeight,
            presets.describe(), range,
            ngxBytes > 0 ? String.format(Locale.ROOT, "%.1f MB", ngxBytes / 1048576.0) : "n/a",
            frame.imageBytes() / 1048576.0));
    }

    private void reportTiming(long now) {
        if (now - lastStatusNanos < 1_000_000_000L) {
            return;
        }
        lastStatusNanos = now;
        String text = frame.timing().describe() + String.format(Locale.ROOT, " (render %dx%d -> %dx%d)",
            frame.renderWidth, frame.renderHeight, frame.outputWidth, frame.outputHeight);
        RrStatus.setQuiet("RR GPU time", text);
        if (now - lastTimingLogNanos >= 10_000_000_000L) {
            lastTimingLogNanos = now;
            RrLog.info("RR GPU time: " + text);
        }
    }

    private void closeRetired() {
        if (retired != null) {
            try {
                retired.close();
            } catch (Throwable t) {
                RrLog.warn("Closing the failed RR frame failed: " + t);
            }
            retired = null;
        }
    }

    private void closeFrame() {
        anchor = null;
        if (frame != null) {
            try {
                frame.close();
            } catch (Throwable t) {
                RrLog.warn("Closing the RR frame failed: " + t);
            }
            frame = null;
        }
    }

    /** Frees the frame, shuts NGX down and forgets the device. For the harness; the game exits without it. */
    public void teardown() {
        closeRetired();
        closeFrame();
        if (ngx != null && ngxReady) {
            ngx.shutdown();
        }
        ngxReady = false;
        ngxProblem = null;
        ngxSettings = null;
        device = null;
    }
}
