# DLSS Frame Generation

This note covers the licence check, the feasibility study and the design of DLSS Frame Generation
(DLSS-G, with Multi Frame Generation) in the mod, and the state of the work. The feature is off by
default ("Frame generation: Off").

## Licence

DLSS-G is part of the DLSS SDK. The SDK on disk is `<DLSS SDK folder>`
(DLSS 310.9.1, the folder `harness_dll_dir` in `gradle.properties` points into). Its `LICENSE.txt` is the
"NVIDIA RTX SDKs LICENSE" of March 14, 2024 (git blob `80756566d773cdac55179c5ae16c4495df7f73b5`), the same
licence that already covers DLSS-RR in this repo. It names the DLSS SDK and NGX SDK, so it governs DLSS-G
through NGX. Streamline is not used, so its licence does not apply.

Clauses that matter for this plan:

- §1: "NVIDIA hereby grants you a non-exclusive, non-transferable license ... to: a. Install and use the
  SDK, ... c. Distribute any software and materials within the SDK ... as incorporated in object code
  format into a software application subject to the distribution requirements indicated in this license."
- §4(b): "you may not copy, sell, rent, sublicense, transfer, distribute, modify, or create derivative
  works of any portion of the SDK."
- §4(d): "You may not bypass, disable, or circumvent any technical limitation, encryption, security,
  digital rights management or authentication mechanism in the SDK."
- Supplement §1: "the DLSS SDK, NGX SDK ... are licensed for you to develop applications only for their use
  in systems with NVIDIA GPUs."
- Supplement §4: notify NVIDIA "prior to commercial release of an application".
- Supplement §7.1(b): "For applications that incorporate the DLSS SDK or NGX SDK or portions thereof, you
  must attribute the use of the applicable SDK and include the NVIDIA Marks on splash screens, in the about
  box of the application (if present), and in credits for game applications."

The DLSS-FG Programming Guide (`doc/DLSS-FG Programming Guide.pdf`, 310.7.0) adds no use restriction on
frame generation. It requires an RTX 40-series GPU for DLSS-G and an RTX 50-series GPU for MFG, and says
the development DLL draws the watermark "DLSSG SDK - DO NOT DISTRIBUTE - CONTACT NVIDIA TO OBTAIN DLLs FOR
YOUR TITLE". It recommends Streamline but documents the NGX path in full. The NGX header comments ("Any
use ... without an express license agreement from NVIDIA Corporation is strictly prohibited") refer to the
licence above.

Verdict: allowed. Nothing NVIDIA-owned enters the repo or the jar; the user supplies `nvngx_dlssg.dll`; no
check is bypassed (NGX loads and verifies the DLL and reports `MultiFrameCountMax` itself; the mod only
reads it). The public alpha follows §2 and Supplement §7.1(b) as `THIRD-PARTY-NOTICES.md` describes: the
shim (which holds `nvsdk_ngx_d.lib` object code) ships only under `licenses/rr_shim-binary-terms.txt`, and
the release is free and non-commercial (Supplement §4).

vsdlssg (Kim2091, PolyForm Noncommercial 1.0.0) was read for how it drives DLSS-G through NGX: one
evaluate per generated frame, normalised motion scale (1 / size), `BackbufferFrameID`, and the
`OutputDisableInterpolation` buffer. No file is copied; the shim's Vulkan code is new.

## Feasibility

### Presentation

Minecraft 26.3 presents through renderpearl's `GlSurface`: `Minecraft.renderFrame` calls
`blitFromTexture(encoder, mainRenderTarget colour)`, which blits the finished frame (world, hand and GUI)
to the default framebuffer, then `present()`, which is `SDL_GL_SwapWindow`. GL cannot show a frame between
two of these swaps without the render thread, and the render thread is the bottleneck (ptpack is
CPU-bound at about 35 fps). DLSS-G needs the generated frames shown at even intervals between real frames
while the next real frame is being rendered.

So the mod presents through its own Vulkan swapchain, from a native present thread in the shim:

- `blitFromTexture` and `SDL_GL_SwapWindow` are skipped while frame generation runs. The finished GL
  frame is copied into a shared image and handed to the present thread.
- The swapchain lives on the game window's HWND. If the driver refuses a swapchain on a window that has a
  GL pixel format, the shim creates a disabled child window over the client area (mouse and keyboard go to
  the game window: the child is `WS_DISABLED` and answers `WM_NCHITTEST` with `HTTRANSPARENT`). The
  "Swapchain window" debug option forces either.
- Linux (`native/src/fg_window_linux.cpp`; Win32 is in `fg_window_win32.cpp`): on X11 the same choice
  between the game window and a child X11 window, made over the shim's own xcb connection; the child has
  no event mask, so input propagates to the game window. On Wayland the swapchain always goes on a
  desynchronised subsurface of SDL's `wl_surface`, with an empty input region and a `wp_viewporter`
  destination of the window's logical size. A swapchain on the game surface itself is never tried: the
  driver's WSI creates a second `wp_linux_drm_syncobj_surface_v1` for a surface EGL already set one up
  for, a protocol error that kills the game's Wayland connection. libxcb and libwayland-client are loaded
  with `dlopen`. `fg_start_info` (ABI 2) carries the window system, the `wl_display` and the logical size.
- On Linux the present thread has a 64 MiB stack, and `fg_query`, the extension queries and `fg_stop` run
  on the shim's NGX thread, because NVIDIA's Linux NGX keeps about 1 MiB on the stack.
- Vsync follows Minecraft's option: FIFO with vsync on, IMMEDIATE (else MAILBOX, else FIFO) with it off.
- Resizing: `GlSurface.configure` gives the new size; the shim resizes the child window, recreates the
  swapchain, and the mod recreates its images and the DLSS-G feature at the new size. Minimised windows
  are not rendered by Minecraft, so nothing is submitted.
- Latency: DLSS-G holds the real frame back by m/(m+1) of a real frame interval (about 14 ms at 2x and
  21 ms at 4x at 35 fps), plus the time from the end of the frame to the generated frames being ready
  (3 to 7 ms in the harness). Reflex is not available through NGX on this path (the Reflex SDK is a
  separate licence and needs the game's input and simulation markers). The mod instead keeps the queue
  short: there are two image sets, the render thread waits at the start of a frame (before it renders)
  only when the set it needs is still being read, and the pacer drains a waiting frame instead of
  letting it add a frame of latency. Vulkan's `VK_NV_low_latency2` would be the next step and is not used.
- Multi Frame Generation and vsync: the swapchain has max(3, minImageCount) images in every mode. With
  vsync off (IMMEDIATE or MAILBOX) the m generated frames and the real frame go out at the paced times.
  With vsync on (FIFO) the output rate (real fps x (m + 1)) must stay at or below the refresh rate: above
  it, acquiring an image blocks until a vblank, the presents bunch up, the next real frame waits in the
  queue, and the pacer shortens its steps and finally drops the remaining generated frames ("dropped
  late"). More swapchain images would only add latency there, so the count does not grow with m.
- The shim records all m evaluations in one submit and presents the first generated frame when all are
  done. NVIDIA's guide suggests presenting the first one as soon as its own evaluation ends; at 4x that
  would save about the time of two evaluations (the harness measured 1.5 ms of DLSS-G GPU time at 2x and
  2.8 ms at 4x in total). Not done yet: it needs a submit and a fence per generated frame.
- HUD and GUI: Minecraft draws the GUI after the level, into the same target. The mod copies the target
  just before `GuiRenderer.render` (the HUD-less colour), and right before the blit (the final colour). It
  then builds a UI image (colour where the two differ, alpha 1; 0 elsewhere), which satisfies DLSS-G's
  `backbuffer = ui + (1 - alpha) * hudless` exactly. DLSS-G gets the HUD-less colour and the UI, so the
  crosshair, hotbar, chat and F3 text are not warped. Translucent UI is treated as opaque: the scene
  under a translucent chat background updates at the real frame rate.
- Menus: when a screen is open (pause, inventory, chat, the config screen) or no level renders, frames
  pass through 1:1 and DLSS-G resets on the next game frame.

### Inputs

DLSS-G needs depth, motion vectors and camera data for the final frame.

- Motion vectors: the same render-resolution motion RR gets (SSBO 9 plane 0, render pixels, current to
  previous). DLSS-G gets them with `mvecScale = 1 / render size`, so they are normalised.
- Depth: DLSS-G needs hardware (non-linear) depth consistent with its matrices. The mod converts the
  pack's linear view depth (SSBO 9 plane 1, the depth RR gets) with the frame's own projection, so depth,
  motion and `cameraViewToClip` match by construction. Both are at render resolution, the size DLSS-G is
  created with as its render size.
- Both are captured in the Iris hook right after RR ran, so they belong to the frame whose colour is
  presented. Frames without them (another dimension, no RR guides, Bypass RR) pass through.
- Orientation: GL stores row 0 at the bottom. The mod stores all DLSS-G inputs upright (row 0 at the top,
  as NGX expects), so it negates motion Y; the matrices need no clip flip. Debug toggles exist for both.
- Matrices: `cameraViewToClip` is Iris's unjittered `gbufferProjection` with depth mapped to [0, 1];
  `clipToPrevClip` is built from this and the previous frame's view-projection, both relative to a world
  anchor near the camera for float precision. The jitter (the pack's R2 jitter, the same RR gets) goes to
  `jitterOffset`.
- The final frame is RR's upscaled output plus the pack's post-processing. The HUD and hand are covered
  above. Effects drawn after the pack without depth (Physics Mod smoke) move with the motion of whatever
  is behind them.

### Route

- NGX DLSS-G directly (chosen). The SDK on disk has `nvsdk_ngx_helpers_dlssg_vk.h`; the shim already
  initialises NGX on the mod's Vulkan device for RR; and vsdlssg shows the parameter use. Risks: NGX's
  Vulkan DLSS-G is documented mainly for D3D12; pacing and presentation are the mod's own job; NGX calls
  now come from two threads, so the shim serialises them with one mutex.
- Streamline. It would own pacing and Reflex, but it hooks the application's own swapchain and device
  (here GL and SDL, which it does not support), needs `sl.interposer.dll` and signed Streamline DLLs next to
  the game, and has a separate licence. Not used.

Verdict: feasible, with the presentation moved into the mod.

## Design

```
render thread (GL)                                   present thread (shim, Vulkan queue 1)
renderFrame HEAD: wait until slot s is free
Iris hook, after RR: SSBO 9 -> depth, motion (slot s)
before GuiRenderer.render: colour -> hudless (s)
blitFromTexture: colour -> colour (s), UI pass,  ---> wait GL semaphore, NGX DLSS-G x m
  signal, fg_submit; skip GL blit and swap            present interp 1 .. m, then the real frame,
                                                      each 1/(m+1) of the real frame interval apart
```

- Java: `fg/FgRuntime` (slots, GL passes, camera data), `fg/FgHooks` (the mixins' entry, the only class
  that touches Minecraft), `fg/FgNative` (bindings), `fg/FgGl` (compute passes), `fg/FgMatrices`,
  `fg/FgSettings`, `fg/FgMode`, `config/FgConfigScreen`; mixins `GlSurfaceFgMixin`, `MinecraftFgMixin`,
  `GameRendererFgMixin`. The only changes to existing classes: `VkContext` asks for a second queue and the
  surface and swapchain extensions, `RrRuntime` adds the frame generation extensions and calls the guide
  capture, `RrConfig` and the screen gain a separate "Frame Generation" section, and `rr_shim.cpp` takes the
  shared NGX lock.
- Native: `native/src/fg_shim.cpp` and `native/include/fg_shim.h`, built into `rr_shim.dll`.
- Pacing: the present thread measures the real frame interval T (moving average of submit times). The
  first generated frame is presented as soon as DLSS-G is done, but no sooner than half a step after the
  previous real frame; the others follow T / (m + 1) apart, and the real frame last. With a frame already
  waiting the steps shrink to 85 % until the queue is empty; a frame that has waited a whole interval
  drops the remaining generated frames ("dropped late").
- DLSS-G is created with `UserInterfaceRecompositionEnabled` when the HUD-less colour and the UI image are
  given, and is recreated when the window, the render size or that flag changes. `BackbufferFrameID`
  counts every frame the present thread handles, also those that pass through.
- Modes: Off, Present only (milestone 1: the swapchain path at 1:1), 2x, 3x, 4x. 3x and 4x need
  `MultiFrameCountMax` of 2 and 3; the Status line shows what NGX reports.

## Milestones

All three are built and pass the offline harness (`gradlew runHarness`, `FrameGenTest`), which drives the
same code as the mixins on a hidden SDL window with a GL context, at 1920x1080 (render 960x540) and a
steady 35 fps, with Vulkan validation on. Numbers from one run on the RTX 5080 Laptop GPU (other GPU work
was running on the machine, so treat them as indicative):

| Mode | Presented | Present interval | DLSS-G GPU | Ready after submit |
|---|---|---|---|---|
| Present only | 35.0 fps | 28.57 ms, sd 0.82 | - | 1.7 ms |
| 2x | 70.0 fps | 14.29 ms, sd 1.04 | 1.5 ms | 3.2 ms |
| 4x | 140.0 fps | 7.14 ms, sd 0.68 | 2.8 ms | 6.6 ms |

The swapchain was created on the GL window itself (the child window fallback was not needed), NGX
reports `MultiFrameCountMax` 5, and no validation error names an object of the mod. Not yet tested in
game:

1. Present through the mod at 1:1 ("Present only"): pacing and input feel against Off.
2. 2x frame generation.
3. 3x and 4x.

## Install

1. `build\libs\phaserr-<version>.jar` into the instance's `mods` folder.
2. `native\build\Release\rr_shim.dll` into `<instance>\minecraft\config\phaserr\`.
3. `nvngx_dlssg.dll` into the same folder as `nvngx_dlssd.dll` (the "DLL folder"). The SDK's `rel` copy
   has no watermark.

## What to test

- Present only: frame times and input feel against Off, vsync on and off, windowed and fullscreen,
  resizing, alt-tab, minimise.
- 2x, 3x, 4x: the Status line "Frame generation" (presented and real rate, interval spread), latency on
  mouse flicks, the HUD, chat and F3 text, menus opening and closing, fast camera turns, and artefacts
  around foliage, water and particles.

## Risks

- Never run in Minecraft yet. The hooks (`GlSurface.configure`, `blitFromTexture`, `present`,
  `Minecraft.renderFrame`, `GameRenderer.render` before `GuiRenderer.render`) were read from the 26.3 jar
  with `javap`; if the swap hook does not apply, frame generation stops itself with a status line.
- Presenting Vulkan on the window that holds the GL context worked in the harness; whether GL presents
  cleanly again after frame generation is turned off in game is not tested.
- The DLSS-G conventions the mod relies on: motion normalised by `1 / render size`, depth from the
  unjittered projection mapped to [0, 1], `jitterOffset` in render pixels, row-major matrices for row
  vectors, upright images. Debug toggles exist for motion X/Y, clip Y and the jitter.
- Translucent UI (chat background, hotbar) is treated as opaque UI, so the scene under it updates at the
  real frame rate.
- Effects drawn after the pack's final pass that have no motion (Physics Mod smoke and fire) move with
  the surface behind them in generated frames.
- No Reflex. The added latency is the interpolation delay above.
- VRAM: two image sets (three window-size RGBA8 images and two render-size images each), four window-size
  RGBA8 images in the present thread, plus DLSS-G's own memory.
- NGX calls now come from two threads and are serialised by one mutex in the shim.

## Handoff

State: all milestones built and harness-tested; nothing is tested in game. Next steps: run the in-game
checks under "What to test", then tune from the Status line ("Frame generation"). Code: `fg/` (Java),
`native/src/fg_shim.cpp`, `native/include/fg_shim.h`, the three `*FgMixin` classes, and
`src/harness/.../FrameGenTest.java`.
