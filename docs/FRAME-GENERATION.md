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

## Vulkan backend (Iris 1.12)

Status: built, not run on a GPU yet. Code: `fg/FgVkRuntime`, `fg/FgVkPasses`, `fg/FgVkQueue`,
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
   family transfer: `fg_start_info.flags = FG_START_NATIVE_IMAGES` (ABI 3) makes the present thread's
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
6. Synchronisation: at the start of the frame (`renderFrame` HEAD) the render thread waits on the CPU for
   a free slot (`fg_begin_slot`), and when the present thread signalled the slot's `vkDone`, the frame's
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

### Open questions (to reconcile with the OpenGL input work)

The Vulkan path builds its inputs to the OpenGL path's conventions, so a change to those (motion scale and
subrects, depth, matrices, HUD-less colour, reset) has to be mirrored in `FgVkPasses`/`FgVkRuntime.endFrame`:

- Iris 1.12 on Vulkan: whether `CapturedRenderingState`'s `gbufferProjection` is the OpenGL-style matrix
  (depth -1..1) the depth conversion assumes (`projZ`, `projW` = elements 10 and 14), or already Vulkan's.
- Whether SSBO 9 rows are in the render targets' (OpenGL) order on Vulkan, as DLSS-RR's direct copies
  imply, so the row flip and the motion Y sign match the OpenGL path's.
- The debug toggles (motion X/Y, clip Y, jitter) apply to both backends.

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

- The Vulkan backend's path (section above) is built but not run on a GPU.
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
