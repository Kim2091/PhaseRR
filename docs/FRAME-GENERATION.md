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
  with `dlopen`. `fg_start_info` (since ABI 2) carries the window system, the `wl_display` and the logical
  size. ABI 4 changed no struct size: it marks shims that create DLSS-G with its internal size and that
  know `fg_start_info.flags` (`FG_START_NATIVE_IMAGES`, the Vulkan backend). ABI 3 was used by two
  unreleased test builds for one of the two changes each, so the jar refuses it. ABI 5 adds low latency
  (`FG_START_LOW_LATENCY`, the `fg_latency_*` functions, a 14th `fg_stats` value; see "Low latency"), again
  without a struct change. Which shims run:

  | Shim's frame generation ABI | OpenGL backend | Vulkan backend |
  |---|---|---|
  | 5 (this build) | runs | runs, with Reflex when the driver has `VK_NV_low_latency2` |
  | 4 (earlier test builds) | runs | runs without Reflex (the vsync frame cap still applies) |
  | 3 (unreleased test builds) | refused | refused |
  | 2 (0.9.0) | runs without the create fix; log and status line warn | refused |
  | 1 and older | refused | refused |

  The 0.9.0 shim is safe on OpenGL: `fg_start_info` and `fg_frame` have the same layout, the OpenGL path
  leaves `flags` 0 (0.9.0's `reserved`), and DLSS-G then runs as it did in 0.9.0, created without its
  internal size (generated frames as 0.9.0's or worse, never a crash in 0.9.0's use).
- On Linux the present thread has a 64 MiB stack, and `fg_query`, the extension queries and `fg_stop` run
  on the shim's NGX thread, because NVIDIA's Linux NGX keeps about 1 MiB on the stack.
- Vsync follows Minecraft's option: FIFO with vsync on, IMMEDIATE (else MAILBOX, else FIFO) with it off.
- Resizing: `GlSurface.configure` gives the new size; the shim resizes the child window, recreates the
  swapchain, and the mod recreates its images and the DLSS-G feature at the new size. Minimised windows
  are not rendered by Minecraft, so nothing is submitted.
- Latency: DLSS-G holds the real frame back by m/(m+1) of a real frame interval (about 14 ms at 2x and
  21 ms at 4x at 35 fps), plus the time from the end of the frame to the generated frames being ready
  (3 to 7 ms in the harness). The mod keeps the queue short: there are two image sets, the render thread
  waits at the start of a frame only when the set it needs is still being read, and the pacer drains a
  waiting frame instead of letting it add a frame of latency. On the Vulkan backend NVIDIA Reflex runs
  through `VK_NV_low_latency2`, and with vsync on both backends cap the real rate under the refresh rate;
  see "Low latency".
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
  previous, unjittered, not dilated, camera motion included; the sky moves with the camera's rotation).
  DLSS-G gets them with `mvecScale = 1`: they already are pixels of the motion image, the unit the
  guide asks for (see "Input audit").
- Depth: DLSS-G needs hardware (non-linear) depth consistent with its matrices. The mod converts the
  pack's linear view depth (SSBO 9 plane 1, the depth RR gets) with the frame's own projection, so depth,
  motion and `cameraViewToClip` match by construction; the sky and anything past the far plane is 1.
  Both are at render resolution, the size DLSS-G is created with as its internal size
  (`DLSSG.InternalWidth/Height`, set by the shim).
- Both are captured in the Iris hook right after RR ran, so they belong to the frame whose colour is
  presented. Frames without them (another dimension, no RR guides, Bypass RR) pass through.
- Orientation: GL stores row 0 at the bottom. The mod stores all DLSS-G inputs upright (row 0 at the top,
  as NGX expects), so it negates motion Y; the matrices need no clip flip. Debug toggles exist for both.
- Matrices: `cameraViewToClip` is Iris's unjittered `gbufferProjection` with depth mapped to [0, 1];
  `clipToPrevClip` is built from this and the previous frame's view-projection, both relative to a world
  anchor near the camera for float precision. The jitter (the pack's jitter, Halton or R2 by the pack's SSBO 10 size, the same RR gets, with Y
  negated for the upright images; README "Jitter") goes to `jitterOffset` in render pixels.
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

## Input audit

0.9.0's generated frames smeared and warped everywhere, worst near the screen edges (3440x1440, RR
Performance, 4x at about 31 real fps). The inputs were checked one by one against the DLSS-FG Programming
Guide 310.7.0 (`doc/DLSS-FG Programming Guide.pdf` in the SDK) and the SDK headers. None of the fixes
below has been run on a GPU yet; "What to test" says how to confirm each in game.

Wrong, fixed:

| Input | Guide | 0.9.0 | Now |
|---|---|---|---|
| Size of depth and motion at create | "RenderWidth/Height: the resolution at which the game was initially rendered ... the depth and motion vector resources should be this resolution" (5. Feature Lifecycle); `DLSSG.MVecs` and `DLSSG.Depth` "should match the internal width and height you provided when creating the feature" | The shim filled `NVSDK_NGX_DLSSG_Create_Params.RenderWidth/Height`, but the SDK's Vulkan helper `NGX_VK_CREATE_DLSSG` drops them (the D3D12 helper sets `DLSSG.InternalWidth`, `DLSSG.InternalHeight`, `DLSSG.DynamicResolution`; the Vulkan one does not). DLSS-G was created without the size of its 1720x720 guides for a 3440x1440 backbuffer | The shim sets the three parameters itself before `NGX_VK_CREATE_DLSSG` |
| `mvecScale` | "The value at each pixel represents the distance ... in pixels at the resolution of the motion vector resource"; `DLSSG.MvecScaleX/Y`: "Common values are +-1 (if no scale needs to be applied), or +- the width of the motion vector resource (if motion vectors are in normalized/UV space)" | `1 / render size` with vectors already in pixels: DLSS-G got motion about 1700 times too short, in effect none | 1 |
| `jitterOffset` Y | (no unit or sign given; the images are top-down) | GL's bottom-up Y with upright images | Y negated, like the motion's |
| `reset` | "Set this to true whenever ... the contents of the current frame are unrelated to the contents of the previous frame" | After pass-through frames, a 16-block jump and a moved anchor only | Also whenever RR's history resets (new Iris pipeline or pass list) |

The `mvecScale` row rests on the guide's text. The comment on the field in `nvsdk_ngx_params_dlssg.h`
and `nvsdk_ngx_defs_dlssg.h` ("scale factors used to normalize motion vectors (so the values are in
[-1,1] range)") says the opposite; it reads like Streamline's convention, where the scale normalises.
The two cannot both hold. The guide is newer, written for NGX and explicit, so the mod follows it; the debug
option "FG motion scale 1 / size (0.9.0)" (`frameGeneration.normalizedMotionScale`) sends the old value
for a direct comparison. With the wrong one of the two, generated frames tear apart as soon as the
camera moves.

Checked, right as they were:

- Motion: current to previous, +X right and +Y down after the mod turns the image upright and negates Y,
  camera motion included (`cameraMotionIncluded`), not dilated, not jittered (the pack jitters only its
  raster; both ends of a vector go through the unjittered matrices). The sky carries the camera's
  rotation, not zero. The subrect is the whole image.
- Depth: R32F, hardware depth in [0, 1] of the same unjittered projection as `cameraViewToClip`,
  `depthInverted` false, the same frame as the colour (captured in the Iris hook that ran RR for it).
  With Minecraft's 0.05-block near plane DLSS-G's linear depth `1 / (1 - depth)` is 20 per block, so its
  default near/far partition (600) lies 30 blocks out.
- Matrices: row-major for row vectors (OpenGL's column-major memory layout), this frame's
  `cameraViewToClip` and its inverse without jitter, `clipToPrevClip` from this and the previous
  submitted frame's view-projection. Clip space needs no Y flip: +Y is up in GL and in NGX, and the
  images are upright. `FgInputCheck` (offline harness, no GPU) rebuilds the pack's motion for 256 points
  and finds `clipToPrevClip` predicts it to 0.00 px; a transposed matrix or an unflipped motion Y fails.
- Camera: position relative to the anchor, right/up/forward from the view matrix, near and far from the
  projection, vertical FOV in radians, aspect ratio from the projection (the window's, not a
  render-size ratio; both are equal anyway).
- Colour: the final tonemapped 8-bit frame with the GUI as `pBackbuffer`, the same frame before the GUI
  as `pHudless`, the UI image as `pUI`, all at the window's size; `colorBuffersHDR` false. The hand is
  part of the level, so it is in the HUD-less colour and gets interpolated.
- Per-frame flags: one evaluate per generated frame with `multiFrameIndex` 1 to `multiFrameCount` and
  otherwise identical parameters; menus and frames without guides are not evaluated at all and the next
  game frame resets; `BackbufferFrameID` counts every frame the present thread handles, also those.
  The "dropped by DLSS-G" count is `OutputDisableInterpolation`: three frames at 4x for each reset
  (start, leaving a menu), as designed.

Not the mod's to fix here, still visible:

- Things that move by themselves and have no motion of their own in the pack's buffer (entities, block
  entities, the hand when it swings) get the motion of the camera, so DLSS-G falls back on its optical
  flow for them. That is the motion-vector work, separate from this.
- Translucent GUI (hotbar, chat background, a full-screen overlay) counts as opaque UI, so the scene
  under it updates at the real frame rate.

### Base frame rate

The SDK's guide and UI guidelines name no minimum. What interpolation can do follows from the motion
per real frame: at 31 fps two real frames are 32 ms apart. In a 90 degree/s turn at Minecraft's default
FOV on a 3440-wide window the image moves about 50 output pixels between them in the middle of the
screen and, because of the perspective, three to four times that at the left and right edges (half of
both at 60 fps). A strip that wide at the leading edge exists only in the newer frame and one at the
trailing edge only in the older, so generated frames must stretch one frame's pixels there: some smear
at the screen edges during turns is inherent, worst on an ultrawide, grows with turn speed and shrinks
with the base rate. Disocclusion behind near objects behaves the same. With correct inputs the middle
of the screen should be clean at 31 fps in a steady turn; fast flicks will still smear at the edges.
At 4x three of every four displayed frames are generated (one of two at 2x), so the same errors are on
screen more of the time. For a first impression use 2x at 40 real fps or more.

### Pacing on this display

The reporting display is 3440x1440 at 165 Hz without variable refresh ("Vrr: Never" in KScreen).
The log line was 4x at 30.9 real fps: 136 presented fps, interval 7.33 ms +- 2.20, FIFO. Generated
frames are paced 1/(m+1) of the real interval apart (8.1 ms), but a fixed 165 Hz display shows a frame
only every 6.06 ms, so each one waits for the next refresh: the +- 2.2 ms is that grid, and it reads
as judder. Variable refresh removes it. With vsync on, real fps times the multiplier must stay below
the refresh rate (41 real fps at 4x, 55 at 3x, 82 at 2x on 165 Hz), or FIFO pushes back, frames queue
and latency grows. "queued 16.7 ms" in the same line is a real frame waiting for the present thread,
which paces the previous frame's generated frames before it evaluates the next: latency, not image
quality, and not changed here.

### Diagnostics

Frame Generation page of the config screen (all need a mode other than Off, in a world):

- "Show FG input": Motion, Depth, GUI or Without GUI replaces the game frame with that input exactly as
  DLSS-G gets it (no generated frames while it shows).
  - Motion: black is still. Hue is the direction of the vector (red: the pixel was further right in
    the previous frame, cyan: left, green: lower, violet: higher), brightness `log2(1 + pixels) / 6`
    (full at 63 render pixels). A camera turn must tint the whole screen in one hue up to every edge;
    walking forward gives a colour wheel around the centre.
  - Depth: white at the camera, black 4096 blocks away, the sky dark blue. Edges must line up with the
    game image.
  - GUI: only the HUD on black. Without GUI: the game without the HUD.
- "Check FG inputs": once a second 64 texels of the depth and motion images are read back and the
  motion is compared with what `clipToPrevClip` predicts for a static point at that depth. The
  "Frame generation inputs" line (config screen, Status page, log every 10 s) then ends in
  `matrix check: ... N % within 1 px: ok` while the camera moves over terrain. Moving entities and
  water lower the share; "MISMATCH" means motion and matrices disagree.
- "Frame generation inputs" always shows the sizes, `mvecScale`, jitter, near, far, FOV and aspect.
- "FG motion scale 1 / size (0.9.0)": the old `mvecScale`, to compare. Both backends.
- "Show FG input", "Check FG inputs" and the "Frame generation inputs" line are OpenGL-only: on the Vulkan
  backend the two options are ignored (frames are generated as with them off) and the line is not set.
- NGX's own overlay: `__NGX_SHOW_INDICATOR=1` in the environment makes the development library print
  its version, the output and motion sizes and whether HUD-less and UI arrived.

## Vulkan backend (Iris 1.12)

Status: used in game on Linux (RTX 5080), not yet on Windows. Code: `fg/FgVkRuntime`, `fg/FgVkPasses`, `fg/FgVkQueue`,
`fg/FgNotice`, the Vulkan branches of `fg/FgHooks`; mixins `MinecraftFgMixin` (shared with OpenGL),
`VulkanGpuSurfaceFgMixin`, `VulkanDeviceFgMixin` and (Iris 1.12 config) `VulkanBackendFgQueueMixin`; one
call in `irisvk/VkIrisHook` after DLSS-RR. The shim's present thread, pacing, MFG and DLSS-G evaluation are
the OpenGL path's, unchanged.

### How Minecraft 26.3 presents on Vulkan

Read from the 26.3 jar with `javap -c`:

- `VulkanBackend.createDevice` creates one queue in the graphics family (graphics + compute, checked with
  `SDL_Vulkan_GetPresentationSupport`), plus the compute and transfer queues, which on NVIDIA land in other
  families (`VulkanPhysicalDevice.queueFamilyCreateInfoMap()`: family to queue count, priorities 0).
- `VulkanGpuSurface` makes its `VkSurfaceKHR` with `SDL_Vulkan_CreateSurface` on the game window and
  presents from the graphics queue. Its swapchain format is `R8G8B8A8_UNORM` or `B8G8R8A8_UNORM` in sRGB
  non-linear colour space, like the shim's.
- `Minecraft.renderFrame`: `configure` when needed, `acquireNextTexture`, the frame,
  `GameRenderer.render` (GUI last), then `blitFromTexture` and `present` only if `isAcquired()`, with
  `CommandEncoder.submit` between them. The blit records a transient command buffer that waits on the
  acquire semaphore and signals the present semaphore through `VulkanCommandEncoder.waitSemaphore`,
  `execute` and `signalSemaphore`; `submit` turns the encoder's stages into one `vkQueueSubmit2`.
- The blit flips Y (destination rows `h..0`): Minecraft's Vulkan render targets keep OpenGL's row order.
  The main colour target rests in `VK_IMAGE_LAYOUT_GENERAL`.

### Design choices

1. Whose swapchain presents: the shim's own (option a). Presenting the generated frames into Minecraft's
   swapchain (option b) would need the present thread to share a swapchain that Minecraft acquires,
   recreates in `configure` and destroys from the render thread, with no lock; and pacing inside
   Minecraft's present path would hold the render thread, which is exactly what frame generation must not
   do. Option a reuses the present thread, pacing and window code as they are. While frame generation
   runs, a mixin skips `GpuSurface.acquireNextTexture`; Minecraft's own `isAcquired()` checks then skip its
   blit and present, so its swapchain stays idle (never acquired, never presented) under the mod's.
2. Two swapchains on one window: not used. The game window already holds Minecraft's swapchain; a second
   surface on the same native window is refused by WSI (`VK_ERROR_NATIVE_WINDOW_IN_USE_KHR`) or, on
   Wayland, is the protocol error the OpenGL path already avoids. So on the Vulkan backend the swapchain
   always goes on the child surface: a desynchronised Wayland subsurface, an X11 child window, a Win32
   child window (`fg_window_mode` CHILD whatever "Swapchain window" says). The child takes no input.
3. Device and queue: everything is on Minecraft's own `VkDevice`, where NGX already runs DLSS-RR. A
   `VkQueue` must not be used from two threads, and Minecraft's graphics queue is the render thread's, so
   `VulkanBackendFgQueueMixin` asks `vkCreateDevice` for one more queue in the graphics family (index =
   Minecraft's count there; NVIDIA's family has 16). It is added whenever the mod is enabled, so frame
   generation can be switched on without a restart; when the family is full or the mod was off at start-up,
   the Status line says so. The images stay in that family, so there is no external memory and no queue
   family transfer: `fg_start_info.flags = FG_START_NATIVE_IMAGES` (ABI 4) makes the present thread's
   barriers plain barriers instead of acquires from and releases to `VK_QUEUE_FAMILY_EXTERNAL`.
4. Extensions: `VkNgxBoot` adds frame generation's list (`fg_instance_extensions`,
   `fg_device_extensions`: DLSS-G's NGX requirements, the WSI surface extensions, `VK_KHR_swapchain`) to
   what it already adds for DLSS-RR. A missing device extension keeps frame generation off, never RR; a
   missing instance surface extension is only logged (only the one of the window system in use matters).
5. Inputs: the same as the OpenGL path's, built on the GPU in Minecraft's command buffers:
   - depth and motion: right after DLSS-RR in Iris's composite hook (`VkIrisHook`), a compute pass reads
     the pack's SSBO 9 (plane 0 motion, plane 1 linear depth) and writes the upright depth (r32f storage
     image) and motion (a storage buffer, then `vkCmdCopyBufferToImage` into an RG16F image; an rg16f
     storage image would need `shaderStorageImageExtendedFormats`, which Minecraft does not enable). The
     conversion and signs are the OpenGL path's (`FgVkPasses.GUIDES` is `FgGl.GUIDES` for Vulkan GLSL).
   - HUD-less colour: before `GuiRenderer.render`, an upright blit of the main target, through a
     transient command buffer handed to Minecraft's encoder.
   - final colour and UI: just before `CommandEncoder.submit`, an upright blit of the main target and the UI
     pass (`colour where it differs from the HUD-less colour, alpha 1`).
   - matrices, jitter, reset, camera: `FgMatrices` and the same rules as the OpenGL path, from Iris's
     captured camera (`Iris112Parts.cameraView`).
   The shaders are GLSL compiled at run time with shaderc (Minecraft's Vulkan backend ships and loads it
   for its own shaders); they use only the `Shader` capability.
6. Synchronisation: at the start of the frame (in `Minecraft.run` before the input poll once frame
   generation runs, else at `renderFrame` HEAD) the render thread waits on the CPU for a free slot
   (`fg_begin_slot`), and when the present thread signalled the slot's `vkDone`, the frame's
   submission waits on it (`VulkanCommandEncoder.waitSemaphore`, all commands). The frame's last command
   buffer signals the slot's `renderDone` (the `gl_done` of `fg_frame`). The frame goes to the present
   thread with `fg_submit` only after `CommandEncoder.submit`, so its binary-semaphore wait always has
   its signal submitted first.
7. Pacing and MFG: the present thread's, unchanged (see "Design" above).
8. Errors: any failure turns frame generation off; its objects are freed at the start of the next frame
   (commands of the current frame that Minecraft has not submitted may still name them), and Minecraft
   presents again from that frame. `VulkanDeviceFgMixin` stops the present thread before Minecraft
   destroys its device at exit.

```
render thread (Minecraft's encoder, graphics queue)    present thread (shim, extra graphics-family queue)
renderFrame HEAD: fg_begin_slot, wait vkDone(s)
skip acquireNextTexture (no blit, no present)
VkIrisHook after RR: SSBO 9 -> depth, motion (s)
before GuiRenderer.render: colour -> hudless (s)
before submit: colour -> colour (s), UI pass,
  signal renderDone(s)
after submit: fg_submit                        --->   wait renderDone, NGX DLSS-G x m, present on the
                                                      child surface, signal vkDone
```

### When it cannot run

The reason is on the "Frame generation" Status line, and now also shown once in game (`FgNotice`, both
backends): a toast and a chat line "[PhaseRR] Frame generation is on but not running: <reason>". A failure
shows at once; the normal wait for the first DLSS-RR frame shows only when it lasts 15 s of game frames
(for example a shaderpack without DLSS-RR). Saving the config shows the same reason again if it persists.

### Inputs shared with the OpenGL path

The Vulkan path builds its inputs to the OpenGL path's conventions, including the fixes of "Input audit":

- Motion scale and jitter: `FgVkRuntime.endFrame` fills them with `FgMatrices.fillMotion`, as `FgRuntime`
  does (`mvecScale` 1, or 1 / size with the debug option; the jitter's Y negated). `FgVkPasses.GUIDES`
  flips the rows and applies the same `motionSign` as `FgGl.GUIDES`, so both store the images upright and
  the negation means the same on both.
- Reset: `VkIrisHook` passes RR's reset (new pipeline, new render size, teleport) to
  `FgVkRuntime.onRrFrame`, which resets DLSS-G on the next frame.
- Internal size: the shim's `ensureFeature` takes it from `fg_frame.depth`, which on Vulkan is the
  render-size depth image, so the create fix applies unchanged.
- SSBO 9: the guides pass reads plane 0 (motion) and plane 1 (linear depth), each `4 * w * h` bytes. The
  hit distance (plane 2) and the changed-surface mask (plane 3) are RR's only.
- The debug toggles (motion X/Y, clip Y, jitter, motion scale) apply to both backends; the input views and
  the input check are OpenGL-only (see "Diagnostics").

Still open, for the GPU test:

- Iris 1.12 on Vulkan: whether `CapturedRenderingState`'s `gbufferProjection` is the OpenGL-style matrix
  (depth -1..1) the depth conversion assumes (`projZ`, `projW` = elements 10 and 14), or already Vulkan's.
- Whether SSBO 9 rows are in the render targets' (OpenGL) order on Vulkan, as DLSS-RR's direct copies
  imply, so the row flip and the motion Y sign match the OpenGL path's.

### GPU test plan

Logs to check: `Vulkan backend: added queue 1 of family 0 ... for frame generation's present thread`,
`frame generation device extensions: ...`, `Frame generation started on the Vulkan backend ...`, the
"Frame generation" Status line, and no `VUID` lines with the validation layer on.

1. Present only: the picture must match Off (orientation, colour, no flicker); resize, fullscreen,
   minimise; vsync on and off.
2. 2x, 3x, 4x: presented rate, HUD stability, camera turns, menus opening and closing.
3. Wayland and X11 (`SDL_VIDEO_DRIVER=x11`), on both window systems toggling frame generation off and on
   again in a world.
4. Failure notice: frame generation on with a pack without DLSS-RR (notice after 15 s), and with
   `libnvidia-ngx-dlssg.so.*` moved away (notice at once).

## Low latency

Status: built (shim ABI 5). In the first in-game test it ran, but the driver's sleep stayed near 0 ms, so
its gain is not confirmed. The report it answers was "frame generation works nicely, just heavy
on latency" (Vulkan backend, 3440x1440 at a fixed 165 Hz, vsync on, VRR off, RTX 5080, driver 620.85.02).

### Where the latency comes from

Read from the code and the 26.3 jar; nothing measured yet (the numbers below are what the status line will
show).

1. Interpolation (inherent): the real frame N is shown only after the m generated frames between N-1 and
   N, about m/(m+1) of a real frame interval after it is ready (8 ms at 2x and 60 real fps, 24 ms at 4x
   and 31 fps), plus DLSS-G's own time (1.5 to 2.8 ms) and the hand-off.
2. Vsync on a fixed-refresh display: FIFO shows one image per refresh (6.06 ms at 165 Hz). When real fps x
   (m + 1) exceeds the refresh rate, the swapchain's three images fill, `vkAcquireNextImageKHR` blocks the
   present thread, the next real frame waits in the present thread's queue ("queued" on the status line)
   and the pacer finally drops generated frames ("dropped late"). Every queued image is a refresh of
   latency (up to about 12 ms with three images), and the frame waiting in the shim's queue adds most of a
   real frame. Before this change the only remedy was the player's own frame limiter.
3. The GPU queue: Minecraft's Vulkan encoder waits, after each `submit`, for the submission before the last
   one (`currentSubmitIndex - 2`), so when the GPU is the bottleneck the render thread runs one frame ahead
   of the GPU. A frame's input is then read while the GPU still works on the previous frame: up to a GPU
   frame of extra latency. With frame generation on, Minecraft's own swapchain is idle, so nothing else
   holds the render thread back (no present back-pressure). This is what Reflex removes.
4. The image-set wait: at `renderFrame` HEAD the render thread waited for a free image set (two sets; the
   present thread frees one once DLSS-G has read it). That wait came after `RenderSystem.pollEvents` and
   the tick's mouse movement, so any time spent there aged the frame's input.
5. Minecraft's frame limiter (`FramerateLimiter.limitDisplayFPS`) runs at the end of `renderFrame`, after
   the frame, which is the right place; it does not add latency of its own beyond its cap.

### How DLSS-G is normally paired with Reflex

In games DLSS-G comes through Streamline: `sl.dlss_g` requires `sl.reflex` (Reflex on whenever frame
generation is) and PCL markers from the game (simulation start/end, render submit start/end, present
start/end, input sample). The game presents once per frame; Streamline's frame generation presents the
generated and real frames from its own thread and marks that queue's work as out of band. Reflex's sleep
at the start of the game's frame is what keeps the render queue empty.

Through NGX directly the application owns all of it. The DLSS-FG Programming Guide (310.7.0) says only
that "DLSS-FG works with NVIDIA Reflex to maintain a responsive experience" and has no Reflex parameter:
DLSS-G's NGX feature takes no markers and no sleep. The Reflex SDK is a separate download and licence and
is not needed on Vulkan, where the same driver mechanism is the extension `VK_NV_low_latency2`:
`vkSetLatencySleepModeNV` (on, boost, minimum interval), `vkLatencySleepNV` (signals a timeline semaphore
when the frame may start), `vkSetLatencyMarkerNV` (the PCL markers per present id),
`vkGetLatencyTimingsNV` (the driver's per-frame report), `vkQueueNotifyOutOfBandNV` (a queue whose work is
not the game's rendering, such as frame generation's) and `VkSwapchainLatencyCreateInfoNV`. It needs
`VK_KHR_present_id` and timeline semaphores. NVIDIA's Linux driver has it (`vulkaninfo` with 620.85.02 on
the RTX 5080: `VK_NV_low_latency2` revision 3, `VK_KHR_present_id`, `VK_KHR_present_id2`,
`timelineSemaphore`); DXVK-NVAPI uses it for Reflex on Linux. There is no Reflex on OpenGL.

### Design

- Device: `VkNgxBoot` adds `VK_NV_low_latency2` and `VK_KHR_present_id` to Minecraft's device whenever the
  mod is enabled and the driver has both (enabling them costs nothing until a mode is set). Minecraft
  already enables `timelineSemaphore`. The `presentId` feature is not enabled and no `VkPresentIdKHR` is
  chained: the markers carry the frame id themselves. A missing extension only leaves Reflex off.
- Shim (`FG_START_LOW_LATENCY`, ABI 5): the swapchain is created with `latencyModeEnable` and gets the
  stored mode again whenever the present thread recreates it; the present queue is marked out of band as
  a present queue (`PHASERR_REFLEX_OOB=render` marks it as a render queue, `0` leaves it in band, for
  testing). `fg_latency_mode`, `fg_latency_sleep`, `fg_latency_marker` and `fg_latency_stats` take the
  swapchain under a shared lock that the present thread takes exclusively to replace or destroy it.
- The sleep: on a thread of the shim's own, as OpenRemix does it (the driver's sleep now and then holds for
  several frames); the render thread waits at most about a frame (the smoothed interval between sleeps,
  8 to 100 ms, and at least the frame cap). Markers and the timing query are skipped while a sleep is in
  progress, since the driver would hold the caller for it.
- Where Minecraft's frame is marked (`MinecraftFgMixin`): in `Minecraft.run`, just before
  `RenderSystem.pollEvents`: the image-set wait (moved here from `renderFrame` HEAD), the Reflex sleep,
  then `SIMULATION_START` and `INPUT_SAMPLE` (`runTick` follows: the ticks, `handleAccumulatedMovement`,
  `renderFrame`). Before `GameRenderer.render`: `SIMULATION_END`, `RENDERSUBMIT_START`. After
  `CommandEncoder.submit`: `RENDERSUBMIT_END`, then `PRESENT_START` and `PRESENT_END` around `fg_submit`,
  the hand-off to the present thread, which is where Streamline puts the game's present. The present
  thread's own presents are not marked (its queue is out of band); marking them would let the driver
  hold the present thread behind a sleep.
- Frame cap: with vsync on (FIFO), the real rate is capped at 99 % of refresh / (m + 1), m being the
  generated frames of the last frame (0 in menus), from SDL's refresh rate of the window's display. With
  Reflex it is the sleep's `minimumIntervalUs`; without it the mod waits at the same point itself
  (OpenGL backend, an ABI 4 shim, a driver without the extension, or a failed `vkSetLatencySleepModeNV`).
  With vsync off there is no cap. The 1 % keeps the FIFO queue from filling over time; the price is one
  repeated refresh about every 100 output frames, which a fixed-rate display shows as a small hitch
  anyway whenever the rates differ.
- Setting: "Low latency (Reflex)", Off, On (default), On + Boost; applies on the next frame, no restart.
  Off is the behaviour before this change, except for the earlier image-set wait.

### What can be measured

- "Frame generation latency" status line (config screen, Status page, log every 10 s): input to present =
  input to hand-off (Java, `System.nanoTime` from the frame start after the sleep to `fg_submit`) +
  hand-off to the real frame's `vkQueuePresentKHR` (shim, `fg_stats` value 13). Scan-out (up to a refresh
  with FIFO, plus the compositor) is not included. Both backends.
- With Reflex: the mean sleep, and the driver's report over the frames it keeps
  (`vkGetLatencyTimingsNV`): simulation start to GPU render end, input sample to GPU render end,
  simulation, submit and GPU render times.
- F3: the entry `phaserr:frame_generation` (off by default, like every entry Minecraft's profiles do not
  name; turn it on in the debug options screen, F3 + F6) shows mode, presented and real fps, input to
  present and whether Reflex or the cap runs.

### First test (d48a893) and the follow-up

- Crash when frame generation was turned off in the config screen (Vulkan, 2x, low latency On): SIGSEGV
  at address 0 in the driver (`libnvidia-glcore.so.620.85.02`) inside Minecraft's own `vkQueueSubmit2`
  (`VulkanQueue$Submission.close` from `VulkanCommandEncoder.submit` in `renderFrame`), right after the
  log's "Frame generation: off (config)". Cause: that build moved the image-set wait to `Minecraft.run`,
  before the input poll, so the wait on the slot's `vkDone` was queued into Minecraft's pending
  submission before the tick; the config screen saved during the tick, and `beginFrame` then stopped
  frame generation and destroyed `vkDone` before Minecraft submitted the wait on it. Not Reflex itself:
  nothing of the mod's was chained into Minecraft's submit in that build. Fix: while such a wait is queued
  (`waitQueued`, cleared after `CommandEncoder.submit`), a stop, restart or failure teardown is put off by
  one frame (`teardownPending`; Minecraft presents that frame itself) and runs at the next frame's start.
  `stop()` now ends the render thread's Reflex calls first; the shim already stops its sleep thread
  before it destroys the swapchain.
- The sleep did nothing: GPU-bound at 10 to 24 real fps the status line showed "sleep 0.1 to 0.2 ms" and
  "no driver timings yet". The driver never completed a frame report, so it had nothing to pace by. That
  build tied neither Minecraft's GPU work nor any present to the frame ids of the markers (no
  `VkLatencySubmissionPresentIdNV`, no `VkPresentIdKHR`), and the only presents came from a queue marked
  out of band. Two experiments, both without a rebuild, none on by default:
  - `PHASERR_REFLEX_OOB=0` (present queue in band) or `=render`.
  - `PHASERR_REFLEX_IDS=1`: the device also gets the `presentId` feature; each of Minecraft's
    `vkQueueSubmit2` of a marked frame carries `VkLatencySubmissionPresentIdNV` with the frame's id
    (`VulkanQueueSubmissionFgMixin`); the real frame's present carries `VkPresentIdKHR` with the same id
    (`FG_START_PRESENT_ID`, generated frames carry none). The start-up log line says which parts are on.
  Try `PHASERR_REFLEX_IDS=1` first, then add `PHASERR_REFLEX_OOB=0`. Success shows as driver timings on the
  "Frame generation latency" line and a sleep of several ms when the GPU is the bottleneck.

### Open questions (GPU test)

- Whether the driver's sleep paces Minecraft's graphics queue when the swapchain's presents come from
  another queue marked out of band. If the "sleep" figure stays 0 while the GPU is the bottleneck, try
  `PHASERR_REFLEX_OOB=render` and `PHASERR_REFLEX_OOB=0`.
- Whether the driver reports GPU times without `VkLatencySubmissionPresentIdNV` on Minecraft's
  submissions (the driver report then shows GPU 0).
- Whether marker calls from the render thread race the present thread's `vkQueuePresentKHR` on the same
  swapchain in the validation layer's view (the spec does not mark these swapchain parameters as
  externally synchronised; the driver is built for Streamline doing the same).

### In-game test plan

1. Log: `Vulkan backend: low latency (Reflex) device extensions added: VK_NV_low_latency2,
   VK_KHR_present_id` at start-up, then `Frame generation started on the Vulkan backend: ... Reflex
   available, low latency setting ON`.
2. 2x, vsync on, Low latency Off: note "Frame generation latency" (input to present), "queued" and
   "dropped late" on the "Frame generation" line, at a spot where the real rate exceeds 82 fps and at one
   where the GPU is the bottleneck.
3. Same spots, Low latency On: real fps at most 81.7 at 2x (40.8 at 4x), "queued" near 0, no "dropped
   late", input to present lower; with the GPU the bottleneck, "sleep" above 0 and lower input to
   present. Flick the mouse to compare the feel.
4. On + Boost: GPU clocks stay up in `nvidia-smi`; latency similar or slightly lower.
5. Vsync off: no cap; Reflex alone.
6. F3 + F6, turn on `phaserr:frame_generation`; F3 shows the line.
7. OpenGL backend (Iris 1.12 on OpenGL): "no Reflex", cap only, latency line present.
8. Resize, fullscreen, minimise and toggle frame generation off and on with Low latency On (swapchain
   recreation under the lock): no hang, no `VUID` with the validation layer.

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
- After the input fixes ("Input audit"): install the jar and the shim together (the jar needs a shim
  whose frame generation ABI is 5, or 4 without Reflex; on OpenGL, 0.9.0's shim still runs, with a warning, but without
  the create fix). Start with 2x, standing on open terrain.
  1. "Check FG inputs" on, turn and strafe: the inputs line must say `ok`.
  2. "Show FG input" Motion and Depth: the checks under "Diagnostics".
  3. Views off, 2x: turn slowly, then fast; walk past a near block. Look at the middle of the screen
     first, then the left and right edges.
  4. If the picture tears apart whenever the camera moves, turn "FG motion scale 1 / size (0.9.0)" on
     and compare; report which one is right.
  5. 4x at the same spot, then with vsync off and on.

## Risks

- The Vulkan backend's path (section above) has run in game on Linux only.
- The OpenGL path's hooks (`GlSurface.configure`, `blitFromTexture`, `present`,
  `Minecraft.renderFrame`, `GameRenderer.render` before `GuiRenderer.render`) were read from the 26.3 jar
  with `javap`; if the swap hook does not apply, frame generation stops itself with a status line.
- Presenting Vulkan on the window that holds the GL context worked in the harness; whether GL presents
  cleanly again after frame generation is turned off in game is not tested.
- The DLSS-G conventions the mod relies on: motion in pixels of the motion image (`mvecScale` 1), depth
  from the unjittered projection mapped to [0, 1], `jitterOffset` in render pixels, row-major matrices
  for row vectors, upright images. Debug toggles exist for the motion scale, motion X/Y, clip Y and the
  jitter. `jitterOffset`'s unit is not settled for NGX (the header's comment says clip space, the guide
  gives none; the mod sends render pixels); it is at most half a render pixel, and "Send FG jitter" off
  sends zero.
- Translucent UI (chat background, hotbar) is treated as opaque UI, so the scene under it updates at the
  real frame rate.
- Effects drawn after the pack's final pass that have no motion (Physics Mod smoke and fire) move with
  the surface behind them in generated frames.
- Low latency's gain is not confirmed: whether the driver's Reflex sleep works on a swapchain whose
  presents come from an out-of-band queue while the game renders on another (see "Low latency", "Open
  questions"). The interpolation delay itself stays.
- VRAM: two image sets (three window-size RGBA8 images and two render-size images each), four window-size
  RGBA8 images in the present thread, plus DLSS-G's own memory.
- NGX calls now come from two threads and are serialised by one mutex in the shim.

## Handoff

State: all milestones built and harness-tested; used in game on Linux. Next steps: run the in-game
checks under "What to test", then tune from the Status line ("Frame generation"). Code: `fg/` (Java),
`native/src/fg_shim.cpp`, `native/include/fg_shim.h`, the three `*FgMixin` classes, and
`src/harness/.../FrameGenTest.java`.
