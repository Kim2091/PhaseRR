package dev.kim2091.photondlssrr.harness;

import static org.lwjgl.opengl.GL20.glUniform1f;
import static org.lwjgl.sdl.SDLInit.*;
import static org.lwjgl.sdl.SDLVideo.*;

import dev.kim2091.photondlssrr.core.RrPreset;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.fg.FgMode;
import dev.kim2091.photondlssrr.rr.PresetChoice;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.rr.RrTestFrame;

import java.nio.file.Path;

import org.lwjgl.opengl.GL;

/**
 * Runs the mod's probe, interop self-test, RR test frame, the matrix, pose delta and depth upscale checks and the real-frame path (DLAA
 * and Performance at 2560x1600 by default, with the hit distance plane, Performance without it and Performance with RR preset E) outside the game, on a hidden SDL window with an OpenGL 3.3 core context like
 * Minecraft's. Not part of the mod jar.
 *
 * Arguments: dllDir shimDir logDir [validation true|false]
 */
public final class Harness {
    private Harness() {
    }

    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("usage: Harness <dir with the NVIDIA RR library> <dir with the shim> <log dir> [validation]");
            System.exit(2);
        }
        Path dllDir = Path.of(args[0]);
        Path shimDir = Path.of(args[1]);
        Path logDir = Path.of(args[2]);
        boolean validation = args.length > 3 && Boolean.parseBoolean(args[3]);
        RrTestFrame.dumpDir = logDir;

        if (!SDL_Init(SDL_INIT_VIDEO)) {
            throw new IllegalStateException("SDL_Init failed");
        }
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, 3);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, 3);
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_CORE);
        // -Dphotondlssrr.harness.showWindow=true maps the window, which presenting needs on Linux; run the
        // harness inside a headless gamescope to keep it off the desktop.
        boolean show = Boolean.getBoolean("photondlssrr.harness.showWindow");
        long window = SDL_CreateWindow("PhaseRR harness", 640, 360, SDL_WINDOW_OPENGL | (show ? 0 : SDL_WINDOW_HIDDEN));
        if (window == 0) {
            throw new IllegalStateException("SDL_CreateWindow failed");
        }
        long context = SDL_GL_CreateContext(window);
        if (context == 0) {
            throw new IllegalStateException("SDL_GL_CreateContext failed");
        }
        SDL_GL_MakeCurrent(window, context);
        GL.createCapabilities();

        RrRuntime rt = RrRuntime.get();
        RrSettings settings = RrSettings.forTests(dllDir, shimDir, logDir, validation);
        rt.configure(settings, 20);
        rt.onPresent(640, 360);
        rt.request(RrRuntime.Action.INTEROP_SELF_TEST);
        rt.onPresent(640, 360);
        rt.request(RrRuntime.Action.RR_TEST_FRAME);
        rt.onPresent(640, 360);
        int frames = Integer.getInteger("photondlssrr.harness.frames", 300);
        int outW = Integer.getInteger("photondlssrr.harness.width", 2560);
        int outH = Integer.getInteger("photondlssrr.harness.height", 1600);
        boolean matrices = MatrixCheck.run();
        boolean poseDelta = PoseDeltaCheck.run();
        boolean fgInputs = FgInputCheck.run();
        boolean depth = DepthUpscaleCheck.run();
        boolean mapBudget = MapBudgetCheck.run();
        boolean migration = ConfigMigrationCheck.run();
        boolean jitter = JitterCheck.run();
        // GL code that runs before the hook in game can leave an error pending, so the first real frame
        // starts with one: glUniform1f with no program bound raises GL_INVALID_OPERATION.
        glUniform1f(0, 0.0f);
        RealFrameTest.Result dlaa = RealFrameTest.run(rt, "DLAA", outW, outH, 1.0f, frames, true);
        RealFrameTest.Result perf = RealFrameTest.run(rt, "Performance", outW, outH, 0.5f, frames, true);
        RealFrameTest.Result guidesOnly = RealFrameTest.run(rt, "Performance without hit distance", outW, outH, 0.5f,
            Math.min(frames, 60), false);
        RealFrameTest.Result iris112 = RealFrameTest.run(rt, "Performance, Iris 1.12 OpenGL colortex0 (mip chain)", outW,
            outH, 0.5f, Math.min(frames, 60), true, true);
        // A non-default preset: the live feature is re-created with it on the next frame and must run.
        rt.configure(settings.withPreset(RrPreset.E), 20);
        RealFrameTest.Result presetRun = RealFrameTest.run(rt, "Performance, preset E", outW, outH, 0.5f,
            Math.min(frames, 60), true);
        String presetStatus = RrStatus.get(PresetChoice.STATUS);
        String featureStatus = String.valueOf(RrStatus.get("RR feature"));
        boolean preset = presetRun.pass() && "E".equals(presetStatus) && featureStatus.contains("preset E;");
        System.out.println("Preset check: " + (preset ? "PASS" : "FAIL") + ", RR preset status " + presetStatus);
        rt.configure(settings, 20);
        int fgFrames = Integer.getInteger("photondlssrr.harness.fgFrames", 150);
        boolean fg = true;
        for (FgMode mode : new FgMode[] {FgMode.PRESENT_ONLY, FgMode.X2, FgMode.X3, FgMode.X4}) {
            FrameGenTest.Result r = FrameGenTest.run(rt, window, mode, 1920, 1080, 0.5f, fgFrames);
            System.out.println(r.summary());
            fg &= r.pass();
        }
        rt.teardown();

        System.out.println();
        System.out.println("==== Status ====");
        for (String line : RrStatus.lines()) {
            System.out.println(line);
        }
        boolean probe = startsWithPass(RrStatus.get("Probe"));
        boolean interop = startsWithPass(RrStatus.get(RrRuntime.label(RrRuntime.Action.INTEROP_SELF_TEST)));
        boolean rr = startsWithPass(RrStatus.get(RrRuntime.label(RrRuntime.Action.RR_TEST_FRAME)));
        System.out.println("==== Result: probe " + (probe ? "PASS" : "FAIL") + ", interop " + (interop ? "PASS" : "FAIL")
            + ", RR " + (rr ? "PASS" : "FAIL") + ", real-frame DLAA " + (dlaa.pass() ? "PASS" : "FAIL")
            + ", real-frame Performance " + (perf.pass() ? "PASS" : "FAIL") + ", real-frame without hit distance "
            + (guidesOnly.pass() ? "PASS" : "FAIL") + ", real-frame Iris 1.12 OpenGL targets "
            + (iris112.pass() ? "PASS" : "FAIL") + ", preset E " + (preset ? "PASS" : "FAIL") + ", matrices " + (matrices ? "PASS" : "FAIL") + ", pose delta "
            + (poseDelta ? "PASS" : "FAIL") + ", frame generation inputs " + (fgInputs ? "PASS" : "FAIL") + ", depth upscale " + (depth ? "PASS" : "FAIL") + ", map budget "
            + (mapBudget ? "PASS" : "FAIL") + ", config migration " + (migration ? "PASS" : "FAIL") + ", jitter "
            + (jitter ? "PASS" : "FAIL") + ", frame generation "
            + (fg ? "PASS" : "FAIL") + " ====");

        SDL_GL_DestroyContext(context);
        SDL_DestroyWindow(window);
        SDL_Quit();
        System.exit(probe && interop && rr && dlaa.pass() && perf.pass() && guidesOnly.pass() && iris112.pass() && preset && matrices
            && poseDelta && fgInputs && depth
            && mapBudget && migration && jitter && fg ? 0 : 1);
    }

    private static boolean startsWithPass(String s) {
        return s != null && s.startsWith("PASS");
    }
}
