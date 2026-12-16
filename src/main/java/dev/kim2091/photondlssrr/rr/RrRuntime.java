package dev.kim2091.photondlssrr.rr;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrMode;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgRuntime;
import dev.kim2091.photondlssrr.gl.GlInterop;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.vk.ExternalHandles;
import dev.kim2091.photondlssrr.vk.SharedImage;
import dev.kim2091.photondlssrr.vk.SharedSemaphore;
import dev.kim2091.photondlssrr.vk.VkContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Everything the mod does on the render thread: the one-time probe, DLSS-RR on real frames, queued debug
 * actions and the debug overlay. Every entry point catches all errors, so a failure disables the feature,
 * never the game.
 */
public final class RrRuntime {
    public enum Action { RESET_HISTORY, INTEROP_SELF_TEST, RR_TEST_FRAME, CLEAR_OVERLAY }

    private enum State { NOT_STARTED, READY, DISABLED }

    private static final RrRuntime INSTANCE = new RrRuntime();
    /** Distance from the world anchor, in blocks, at which the anchor moves to the camera and RR resets. */
    public static final double ANCHOR_RANGE_BLOCKS = 4096.0;
    /** Constants of the older packs' R2 jitter on X and Y ({@link Jitter.Scheme#R2}). */
    public static final float JITTER_A_X = 1.3247179572f;
    public static final float JITTER_A_Y = 1.7548776662f;

    private volatile RrSettings settings;
    private volatile int overlaySeconds = 20;
    private volatile boolean reprobe;
    private State state = State.NOT_STARTED;
    private final ConcurrentLinkedQueue<Action> pending = new ConcurrentLinkedQueue<>();

    private GlInterop.Info glInfo;
    private VkContext vk;
    private Ngx ngx;
    private String shimProblem;
    private boolean ngxReady;
    private boolean deviceFailed;
    private SharedSemaphore glDone;
    private SharedSemaphore vkDone;

    private final List<SharedImage> overlay = new ArrayList<>();
    private long overlayUntilNanos;

    private RrFrame frame;
    private final PresetChoice presets = new PresetChoice();
    private double[] anchor;
    private String frameFailure;
    private int[] failedSize;
    private boolean resetRequested;
    private boolean bypassedLastFrame;
    private long lastFrameNanos;
    private long lastStatusNanos;
    private long lastTimingLogNanos;

    private RrRuntime() {
    }

    public static RrRuntime get() {
        return INSTANCE;
    }

    public RrSettings settings() {
        return settings;
    }

    /** Whether the probe passed and RR can run on real frames. Render thread only. */
    public boolean isReady() {
        return state == State.READY;
    }

    public void configure(RrSettings newSettings, int newOverlaySeconds) {
        RrSettings old = settings;
        settings = newSettings;
        frameFailure = null;
        overlaySeconds = Math.max(1, newOverlaySeconds);
        if (old != null && (!old.dllDir().equals(newSettings.dllDir()) || !old.shimDir().equals(newSettings.shimDir())
            || old.vulkanValidation() != newSettings.vulkanValidation()
            || old.ngxVerboseLog() != newSettings.ngxVerboseLog())) {
            reprobe = true;
        }
    }

    public void request(Action action) {
        pending.add(action);
        RrLog.info("Queued " + action + "; it runs on the next frame");
    }

    /** Called once per presented frame with the GL context current. */
    public void onPresent(int surfaceWidth, int surfaceHeight) {
        RrSettings s = settings;
        if (s == null || !s.enabled()) {
            pending.clear();
            return;
        }
        try {
            if (reprobe) {
                reprobe = false;
                if (state != State.NOT_STARTED) {
                    RrLog.info("Settings changed; tearing down and probing again");
                    teardown();
                    state = State.NOT_STARTED;
                }
            }
            if (state == State.NOT_STARTED) {
                probe(s);
            }
            Action action;
            while ((action = pending.poll()) != null) {
                runAction(s, action);
            }
            drawOverlay(surfaceWidth, surfaceHeight);
        } catch (Throwable t) {
            disable("unexpected error on the render thread", t);
        }
    }

    // Phase 0: log what the GL context and Vulkan offer, and match the GPUs.
    private void probe(RrSettings s) {
        state = State.DISABLED;
        glInfo = GlInterop.probe();
        RrStatus.set("GL", glInfo.renderer() + " | " + glInfo.version() + " | " + glInfo.vendor());
        RrStatus.set("GL interop extensions", String.format(Locale.ROOT,
            "GL_EXT_memory_object=%s %s=%s GL_EXT_semaphore=%s %s=%s",
            yes(glInfo.memoryObject()), ExternalHandles.GL_MEMORY_EXTENSION, yes(glInfo.memoryObjectImport()),
            yes(glInfo.semaphore()), ExternalHandles.GL_SEMAPHORE_EXTENSION, yes(glInfo.semaphoreImport())));
        RrStatus.set("GL device UUID", glInfo.uuidHex() + " (" + glInfo.deviceUuidCount() + " device(s))");

        try {
            Class.forName("org.lwjgl.vulkan.VK10");
            RrStatus.set("LWJGL Vulkan", "org.lwjgl.vulkan.VK10 present");
        } catch (Throwable t) {
            RrStatus.set("Probe", "FAIL: LWJGL Vulkan bindings are not on the classpath (" + t + ")");
            return;
        }

        Path dllDir = s.dllDir();
        StringBuilder reason = new StringBuilder();
        ngx = Ngx.load(s.shimDir(), reason);
        List<String> ngxInstanceExts = List.of();
        if (ngx == null) {
            shimProblem = reason.toString();
            RrStatus.set("Shim", "not loaded: " + shimProblem + " (interop works without it; RR does not)");
        } else {
            RrStatus.set("Shim", ngx.shimPath + " ABI " + ngx.abiVersion());
            try {
                ngxInstanceExts = new ArrayList<>(ngx.instanceExtensions());
                for (String ext : FgRuntime.get().instanceExtensions(ngx)) {
                    if (!ngxInstanceExts.contains(ext)) {
                        ngxInstanceExts.add(ext);
                    }
                }
                RrStatus.set("NGX instance extensions", ngxInstanceExts.isEmpty() ? "none" : String.join(", ", ngxInstanceExts));
            } catch (RuntimeException e) {
                RrStatus.set("NGX instance extensions", "query failed: " + e.getMessage());
            }
        }
        Path rrDll = Ngx.findRrLibrary(dllDir);
        RrStatus.set("RR DLL", rrDll != null ? rrDll + " (present)" : "missing: " + dllDir.resolve(Ngx.RR_DLL_NAME));

        List<String> missing = new ArrayList<>();
        try {
            vk = VkContext.createInstance(ngxInstanceExts, s.vulkanValidation(), missing);
        } catch (Throwable t) {
            RrStatus.set("Probe", "FAIL: could not create a Vulkan instance: " + t.getMessage());
            vk = null;
            return;
        }
        if (!missing.isEmpty()) {
            RrStatus.set("Vulkan instance", "missing NGX instance extensions: " + String.join(", ", missing));
        }
        RrStatus.set("Vulkan instance", String.format(Locale.ROOT, "API %d.%d, validation %s",
            org.lwjgl.vulkan.VK10.VK_VERSION_MAJOR(vk.apiVersion()), org.lwjgl.vulkan.VK10.VK_VERSION_MINOR(vk.apiVersion()),
            vk.validationEnabled() ? "on" : "off"));
        int i = 0;
        for (VkContext.PhysicalDeviceInfo pd : vk.physicalDevices()) {
            RrStatus.set("Vulkan device " + i++, pd.name() + " driver " + pd.driverString() + " UUID " + pd.uuidHex());
        }
        VkContext.PhysicalDeviceInfo match = vk.matchUuid(glInfo.deviceUuid());
        if (match == null) {
            RrStatus.set("GPU match", "FAIL: no Vulkan device has the GL device UUID " + glInfo.uuidHex());
        } else {
            RrStatus.set("GPU match", match.name() + " (UUID " + match.uuidHex() + ")");
        }

        if (match != null && ngx != null) {
            try {
                int[] req = ngx.featureRequirements(vk.instance().address(), match.handle().address());
                RrStatus.set("RR support", req[0] == 0 ? "supported on this adapter"
                    : "not supported, NVSDK_NGX_Feature_Support_Result bits 0x" + Integer.toHexString(req[0]));
            } catch (RuntimeException e) {
                String msg = String.valueOf(e.getMessage());
                RrStatus.set("RR support", msg.contains("NotImplemented")
                    ? "not reported (NGX does not implement this pre-Init query for RR on Vulkan; NGX init checks it)"
                    : "query failed: " + msg);
            }
        }

        boolean ok = glInfo.interopReady() && match != null;
        if (ok) {
            RrStatus.set("Probe", "PASS: all four GL interop extensions are present and the Vulkan GPU matches GL ("
                + match.name() + ")");
            state = State.READY;
        } else {
            List<String> why = new ArrayList<>();
            if (!glInfo.memoryObject()) why.add("GL_EXT_memory_object missing");
            if (!glInfo.memoryObjectImport()) why.add(ExternalHandles.GL_MEMORY_EXTENSION + " missing");
            if (!glInfo.semaphore()) why.add("GL_EXT_semaphore missing");
            if (!glInfo.semaphoreImport()) why.add(ExternalHandles.GL_SEMAPHORE_EXTENSION + " missing");
            if (glInfo.deviceUuid() == null) why.add("no GL device UUID");
            if (match == null) why.add("no matching Vulkan GPU");
            RrStatus.set("Probe", "FAIL: " + String.join("; ", why) + ". The mod stays off.");
        }
    }

    private void runAction(RrSettings s, Action action) {
        if (action == Action.CLEAR_OVERLAY) {
            clearOverlay();
            return;
        }
        if (action == Action.RESET_HISTORY) {
            resetRequested = true;
            RrStatus.set(label(action), "RR history is reset on the next frame");
            return;
        }
        if (state != State.READY) {
            RrStatus.set(label(action), "skipped: " + (RrStatus.get("Probe") == null ? "the probe has not run" : RrStatus.get("Probe")));
            return;
        }
        if (!ensureDevice()) {
            RrStatus.set(label(action), "skipped: " + RrStatus.get("Vulkan device"));
            return;
        }
        try {
            if (action == Action.INTEROP_SELF_TEST) {
                InteropSelfTest.Result r = InteropSelfTest.run(vk, glDone, vkDone);
                RrStatus.set(label(action), r.summary());
                showOverlay(r.images());
            } else if (action == Action.RR_TEST_FRAME) {
                if (!ensureNgx(s)) {
                    RrStatus.set(label(action), "skipped: " + RrStatus.get("NGX"));
                    return;
                }
                // The shim holds one feature, so the live one goes first; it is recreated next frame.
                closeFrame();
                RrTestFrame.Result r = RrTestFrame.run(vk, ngx, vkDone);
                RrStatus.set(label(action), r.summary());
                showOverlay(r.images());
            }
        } catch (Throwable t) {
            RrLog.error(label(action) + " failed", t);
            RrStatus.set(label(action), "FAIL: " + t);
            if (ngx != null) {
                ngx.drainLog();
            }
        }
    }

    private boolean ensureDevice() {
        if (vk.device() != null) {
            return true;
        }
        if (deviceFailed) {
            return false;
        }
        try {
            vk.createDevice(ngx == null ? null : (inst, pd) -> {
                try {
                    List<String> exts = new ArrayList<>(ngx.deviceExtensions(inst, pd));
                    RrStatus.set("NGX device extensions", exts.isEmpty() ? "none" : String.join(", ", exts));
                    for (String ext : FgRuntime.get().deviceExtensions(ngx, inst, pd)) {
                        if (!exts.contains(ext)) {
                            exts.add(ext);
                        }
                    }
                    return exts;
                } catch (RuntimeException e) {
                    RrStatus.set("NGX device extensions", "query failed: " + e.getMessage());
                    return null;
                }
            });
            glDone = new SharedSemaphore(vk);
            vkDone = new SharedSemaphore(vk);
            String missing = vk.missingNgxDeviceExtensions().isEmpty() ? ""
                : "; missing NGX device extensions: " + String.join(", ", vk.missingNgxDeviceExtensions());
            RrStatus.set("Vulkan device", "created on " + vk.matched().name() + ", queue family " + vk.queueFamily()
                + ", " + vk.deviceExtensions().size() + " extensions" + missing);
            return true;
        } catch (Throwable t) {
            deviceFailed = true;
            RrLog.error("Vulkan device creation failed", t);
            RrStatus.set("Vulkan device", "FAIL: " + t.getMessage());
            return false;
        }
    }

    private boolean ensureNgx(RrSettings s) {
        if (ngxReady) {
            return true;
        }
        if (ngx == null) {
            RrStatus.set("NGX", "shim not loaded: " + shimProblem);
            return false;
        }
        if (!vk.missingNgxDeviceExtensions().isEmpty()) {
            RrStatus.set("NGX", "device lacks NGX extensions: " + String.join(", ", vk.missingNgxDeviceExtensions()));
            return false;
        }
        if (Ngx.findRrLibrary(s.dllDir()) == null) {
            RrStatus.set("NGX", Ngx.RR_DLL_NAME + " is missing from " + s.dllDir().toAbsolutePath());
            return false;
        }
        try {
            Path logDir = s.logDir();
            Files.createDirectories(logDir);
            ngx.init(vk.instance().address(), vk.physicalDevice().address(), vk.device().address(),
                vk.vkGetInstanceProcAddr(), vk.vkGetDeviceProcAddr(), s.dllDir(), logDir, s.ngxVerboseLog());
            Ngx.Capability cap = ngx.query();
            RrStatus.set("NGX", String.format(Locale.ROOT,
                "initialised; RR available=%s, needs updated driver=%s (min %d.%d), feature init result 0x%x",
                cap.available(), cap.needsUpdatedDriver(), cap.minDriverMajor(), cap.minDriverMinor(), cap.featureInitResult()));
            if (!cap.available()) {
                ngx.shutdown();
                return false;
            }
            ngxReady = true;
            return true;
        } catch (Throwable t) {
            RrLog.error("NGX init failed", t);
            RrStatus.set("NGX", "FAIL: " + t.getMessage());
            ngx.drainLog();
            return false;
        }
    }

    private void showOverlay(List<SharedImage> images) {
        clearOverlay();
        overlay.addAll(images);
        overlayUntilNanos = System.nanoTime() + overlaySeconds * 1_000_000_000L;
    }

    private void clearOverlay() {
        if (overlay.isEmpty()) {
            return;
        }
        if (vk != null) {
            vk.waitIdle();
        }
        for (SharedImage img : overlay) {
            img.close();
        }
        overlay.clear();
    }

    private void drawOverlay(int surfaceWidth, int surfaceHeight) {
        if (overlay.isEmpty()) {
            return;
        }
        if (System.nanoTime() > overlayUntilNanos) {
            clearOverlay();
            return;
        }
        int margin = 8;
        int x = margin;
        int maxW = Math.max(64, (surfaceWidth - margin * (overlay.size() + 1)) / Math.max(1, overlay.size()));
        try (GlInterop.SavedState saved = new GlInterop.SavedState()) {
            for (SharedImage img : overlay) {
                int w = Math.min(img.width, maxW);
                int h = (int) ((long) w * img.height / img.width);
                int y = surfaceHeight - margin - h;
                GlInterop.blit(img.glFramebuffer, img.width, img.height, 0, x, y, w, h, true);
                x += w + margin;
            }
        }
    }

    /**
     * Runs DLSS-RR on one frame of the shaderpack, from the Iris hook with the GL context current. Returns
     * true when RR wrote its output and the handshake; on false the pack shows its fallback.
     */
    public boolean runFrame(FrameRequest req) {
        RrSettings s = settings;
        if (s == null || !s.enabled()) {
            return false;
        }
        long now = System.nanoTime();
        float frameTimeMs = lastFrameNanos == 0 ? 16.6f : (float) ((now - lastFrameNanos) / 1.0e6);
        lastFrameNanos = now;
        try {
            if (state == State.NOT_STARTED) {
                probe(s);
            }
            if (state != State.READY) {
                return off("off: " + RrStatus.get("Probe"));
            }
            int[] size = {req.outputWidth(), req.outputHeight(), req.renderWidth(), req.renderHeight()};
            if (frameFailure != null && !Arrays.equals(size, failedSize)) {
                RrLog.info("Frame size changed; retrying DLSS-RR after the last error");
                frameFailure = null;
            }
            if (frameFailure != null) {
                return off("off after an error (reload the shaderpack, resize the window or press Save in the "
                    + "config screen to retry): " + frameFailure);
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
            if (!ensureDevice()) {
                return off("off: " + RrStatus.get("Vulkan device"));
            }
            if (!ensureNgx(s)) {
                return off("off: " + RrStatus.get("NGX"));
            }

            boolean reset = req.reset() || resetRequested || bypassedLastFrame;
            resetRequested = false;
            bypassedLastFrame = false;
            if (frame == null || frame.renderWidth != req.renderWidth() || frame.renderHeight != req.renderHeight()
                || frame.outputWidth != req.outputWidth() || frame.outputHeight != req.outputHeight()
                || frame.mode != mode.ngx || presets.changed(s.preset())) {
                closeFrame();
                frame = new RrFrame(vk, ngx, glDone, vkDone, req.renderWidth(), req.renderHeight(),
                    req.outputWidth(), req.outputHeight(), mode.ngx, presets.toTry(s.preset()));
                presets.created(s.preset(), frame.preset, frame.presetFallback);
                reset = true;
                describeFrame(mode);
            }

            boolean useHitDistance = req.hasHitDistance() && s.specularHitDistance() && req.view() != null;
            float[] worldToView = null;
            float[] viewToClip = null;
            if (useHitDistance) {
                CameraView v = req.view();
                if (anchor == null || reset || distance(anchor, v) > ANCHOR_RANGE_BLOCKS) {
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
            RrStatus.setIfChanged("Hit distance", hitDistanceStatus(req, s, useHitDistance));

            Jitter.Scheme jitter = Jitter.current();
            float jx = jitter.x(req.frameCounter());
            float jy = jitter.y(req.frameCounter());
            boolean useChangeMask = req.hasChangeMask() && s.changeMask() && ngx.supportsChangeMask();
            RrStatus.setIfChanged("Changed-surface mask", changeMaskStatus(req.hasChangeMask(), s, ngx, useChangeMask));
            frame.run(new RrFrame.Sources(req.colorTexture(), req.normalBuffer(), req.albedoBuffer(),
                    req.motionDepthBuffer(), req.handshakeBuffer(), req.colorTexture(), useHitDistance, useChangeMask),
                new RrFrame.Params(req.frameCounter(), jx, jy, reset, frameTimeMs, worldToView, viewToClip),
                s.invertJitterX(), s.invertJitterY());
            FgRuntime.get().onRrFrame(req, s.invertJitterX() ? -jx : jx, s.invertJitterY() ? -jy : jy);
            ngx.drainLog();
            RrStatus.setIfChanged("RR", "running");
            reportTiming(now);
            return true;
        } catch (Throwable t) {
            frameFailure = String.valueOf(t);
            failedSize = new int[] {req.outputWidth(), req.outputHeight(), req.renderWidth(), req.renderHeight()};
            RrLog.error("DLSS-RR on a real frame failed; the pack's fallback is shown", t);
            if (ngx != null) {
                ngx.drainLog();
            }
            closeFrame();
            RrStatus.set("RR", "FAIL: " + t);
            return false;
        }
    }

    /**
     * Vulkan backend, once per hooked frame: runs the queued actions that apply there (reset history);
     * the OpenGL interop tests are skipped with a status line.
     */
    public void drainActionsVulkan() {
        Action action;
        while ((action = pending.poll()) != null) {
            if (action == Action.RESET_HISTORY) {
                resetRequested = true;
                RrStatus.set(label(action), "RR history is reset on the next frame");
            } else if (action != Action.CLEAR_OVERLAY) {
                RrStatus.set(label(action), "skipped: it tests the OpenGL interop, and the game runs on Vulkan");
            }
        }
    }

    /** Vulkan backend: whether a history reset was asked for since the last call. */
    public boolean takeResetRequest() {
        boolean r = resetRequested;
        resetRequested = false;
        return r;
    }

    /** Called by the Iris hook when the shaderpack pipeline changes; an error from the last one is retried. */
    public void pipelineChanged() {
        if (frameFailure != null) {
            RrLog.info("Shaderpack pipeline changed; retrying DLSS-RR after the last error");
            frameFailure = null;
        }
    }

    /** Called by the Iris hook when no RR frame can run; frees the RR images if there are any. */
    public void noFrame(String reason) {
        if (frame != null) {
            RrLog.info("Releasing DLSS-RR resources: " + reason);
            closeFrame();
        }
        RrStatus.setIfChanged("RR", reason);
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

    private static String hitDistanceStatus(FrameRequest req, RrSettings s, boolean used) {
        if (used) {
            return "yes";
        }
        if (!req.hasHitDistance()) {
            return "no (the pack's SSBO 9 has no hit distance plane; it needs 12 or more bytes per pixel)";
        }
        if (!s.specularHitDistance()) {
            return "no (off in the config)";
        }
        return "no (Iris has not captured the camera matrices)";
    }

    /** The status line of the changed-surface mask, on both backends. */
    public static String changeMaskStatus(boolean packHasMask, RrSettings s, Ngx ngx, boolean used) {
        if (used) {
            return "yes";
        }
        if (!packHasMask) {
            return "no (the pack's SSBO 9 has no mask plane; it needs 16 or more bytes per pixel)";
        }
        if (!s.changeMask()) {
            return "no (off in the config)";
        }
        return "no (" + Ngx.SHIM_NAME + " is ABI " + ngx.abiVersion() + "; the mask needs ABI 4)";
    }

    /**
     * The R2 jitter of packs before 2026-12-10, frac(a * frameCounter + 0.5) * 2 - 1, in float like Iris's
     * custom uniforms (half of it is the offset in render pixels). Only {@link Jitter.Scheme#R2} uses it.
     */
    public static float r2(float a, int frameCounter) {
        float x = a * (float) frameCounter + 0.5f;
        return (x - (float) Math.floor(x)) * 2.0f - 1.0f;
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
            "%s, render %dx%d -> output %dx%d, preset %s%s; VRAM: NGX %s, shared images %.1f MB",
            mode, frame.renderWidth, frame.renderHeight, frame.outputWidth, frame.outputHeight,
            presets.describe(), range,
            ngxBytes > 0 ? String.format(Locale.ROOT, "%.1f MB", ngxBytes / 1048576.0) : "n/a",
            frame.sharedBytes() / 1048576.0));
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

    /** The Vulkan context once its device exists and NGX is initialised, else null. For frame generation. */
    public VkContext readyContext() {
        return state == State.READY && ngxReady && vk != null && vk.device() != null ? vk : null;
    }

    /** The loaded shim, or null. */
    public Ngx shim() {
        return ngx;
    }

    /** The live RR frame, or null. For the harness. */
    public RrFrame liveFrame() {
        return frame;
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

    private void disable(String what, Throwable t) {
        RrLog.error("Disabled after " + what, t);
        RrStatus.set("Probe", "DISABLED after " + what + ": " + t);
        state = State.DISABLED;
        try {
            overlay.clear();
        } catch (Throwable ignored) {
        }
    }

    /** Releases NGX and Vulkan objects. Used on a settings change and by the harness; the game exits without it. */
    public void teardown() {
        FgRuntime.get().shutdown();
        closeFrame();
        clearOverlay();
        if (ngx != null && ngxReady) {
            ngx.shutdown();
        }
        ngxReady = false;
        ngx = null;
        if (vk != null) {
            vk.waitIdle();
            if (glDone != null) glDone.close();
            if (vkDone != null) vkDone.close();
            vk.close();
        }
        glDone = null;
        vkDone = null;
        vk = null;
        deviceFailed = false;
        shimProblem = null;
    }

    public static String label(Action action) {
        return switch (action) {
            case RESET_HISTORY -> "Reset history";
            case INTEROP_SELF_TEST -> "Interop self-test";
            case RR_TEST_FRAME -> "RR test frame";
            case CLEAR_OVERLAY -> "Clear overlay";
        };
    }

    private static String yes(boolean b) {
        return b ? "yes" : "NO";
    }
}
