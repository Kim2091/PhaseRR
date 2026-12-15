# PhaseRR

A Fabric mod for Minecraft 26.3 that runs NVIDIA DLSS Ray Reconstruction for Phase Shaders next to
Iris. Iris 1.12 is the main target; Iris 1.11.7 keeps working. On the OpenGL backend (Iris 1.12 or 1.11.7) it creates its own
Vulkan device on the same GPU as the GL context, shares images and semaphores with GL
(`GL_EXT_memory_object_win32` and `GL_EXT_semaphore_win32` on Windows, `GL_EXT_memory_object_fd` and
`GL_EXT_semaphore_fd` on Linux), and calls NGX through a small native shim. On
the Vulkan backend (Iris 1.12 only) NGX runs in Minecraft's own Vulkan device and command buffer (see
"Vulkan backend" below). One jar loads on both Iris builds, and with Iris 1.12 it picks the path from the
backend Minecraft runs on. This is a free, non-commercial alpha; see "Licensing" below.

| | Iris 1.11.7, OpenGL | Iris 1.12, OpenGL | Iris 1.12, Vulkan |
|---|---|---|---|
| DLSS-RR | OpenGL interop | OpenGL interop | Minecraft's device |
| Entity motion vectors | yes | yes | yes |
| Changed-surface mask | yes | yes | yes |
| Full-window depth | yes | yes | not ported |
| Faster shadow pass (voxels kept) | no | yes | yes |
| Frame generation | yes | yes (not tested in game) | yes (needs the shim of 0.10.0) |
| Debug interop tests | yes | yes | skipped |

Iris 1.12 on OpenGL and entity motion vectors with Iris 1.12 are new in 0.7.0 and not tested in game yet.

Since version 0.3.0 the mod runs DLSS-RR on the real frames of Phase Shaders: a mixin into Iris's composite renderer runs RR just before `composite4`, reads the
guides the pack's `composite3_a` compute pass writes into SSBOs 2, 3 and 9, replaces colortex0 with the
full-resolution RR output and writes a handshake into SSBO 10. Without the handshake the pack shows its
fallback (bilinear upscale of the render image, red square in the top right corner). Since 0.3.0 RR
also gets the pack's specular hit distance and the camera matrices, so it moves reflections with their
own motion.

Windows and Linux are supported, with the same features on both. On Linux, frame generation presents
on X11 and on Wayland (see "Frame generation" below).

## What you need

- JDK 25 (Prism's `java-runtime-epsilon` is used through `gradle.properties`).
- Windows: Visual Studio 2022 with MSVC and the Windows SDK, the Vulkan SDK headers
  (`C:\VulkanSDK\1.4.357.0`).
- Linux: CMake, GCC or Clang with C++17, and the Vulkan, libxcb and libwayland-client headers
  (`vulkan-headers libxcb wayland` on Arch, `libvulkan-dev libxcb1-dev libwayland-dev` on Debian/Ubuntu).
  The shim loads libxcb and libwayland-client at run time, so neither is a link dependency.
- An NGX / DLSS SDK on disk, for example a checkout of https://github.com/NVIDIA/DLSS. It is never copied
  into this repo.
- NVIDIA's RR library, which you supply yourself: `nvngx_dlssd.dll` on Windows (the SDK's
  `lib/Windows_x86_64/dev` or `rel` folder), `libnvidia-ngx-dlssd.so.<version>` on Linux (the SDK's
  `lib/Linux_x86_64/dev` or `rel` folder). For frame generation, `nvngx_dlssg.dll`
  (`libnvidia-ngx-dlssg.so.<version>` on Linux) from the same folder.

## Build

```powershell
# Native shim (links nvsdk_ngx_d.lib from the SDK you point at)
.\native\build.ps1 -NgxSdkDir C:\path\to\DLSS

# Mod jar -> build\libs\phaserr-<version>.jar (bundles the shims and the Iris GPU Profiler, see below)
.\gradlew build -Pbundled_shim_dir=C:\path\to\folder\with\both\shims
```

On Linux:

```sh
# Native shim -> native/build-linux/Release/librr_shim.so (links libnvsdk_ngx.a from the SDK)
NGX_SDK_DIR=/path/to/DLSS ./native/build.sh

./gradlew build -Pbundled_shim_dir=/path/to/folder/with/both/shims
```

The Linux shim links libstdc++ statically and exports only the `rr_` and `fg_` functions, so it depends
on nothing but glibc. It runs every NGX call on its own thread with a 64 MiB stack: NVIDIA's Linux NGX
runtime keeps about 1 MiB on the stack in some calls, more than the JVM gives Minecraft's render thread.

`gradle.properties` names the folder with the Mod Menu, Cloth Config and Iris 1.11.7 jars to compile
against (`local_mods_dir`), and optionally the folder with the Iris 1.12 jar (`iris_vulkan_dir`, defaults
to `local_mods_dir`). The Iris 1.12 half (`src/irisvk`) is compiled against 1.12 and packed into the same
jar. With one of the two Iris jars disabled in the mods folder, point both at copies, for example
`.\gradlew build -Plocal_mods_dir=<folder with iris 1.11.7> -Piris_vulkan_dir=<folder with iris 1.12>`.

The jar bundles `rr_shim.dll` and `librr_shim.so` from `bundled_shim_dir` (a folder holding both, for
example an unpacked release; the shims of the two systems are built on their own systems) with
`licenses/rr_shim-binary-terms.txt`, and nests the one `iris-gpu-profiler-*.jar` found in
`bundled_profiler_dir` (defaults to `local_mods_dir`). `-Pbundle=false` builds a jar without them for
quick local tests; it then uses whatever shim is in `config/phaserr/`. The build excludes any
`nvngx_*.dll` or `libnvidia-ngx-*` file from the jar. `gradlew check` runs `checkInstall`, an offline test
of the shim copy and the download (local server, placeholder files); `-PinstallCheckReal=true` also
downloads the real Linux files from NVIDIA into a temporary folder and checks their SHA-256.

## Install

1. Put the PhaseRR jar in the instance's `mods` folder (remove any older PhaseRR jar).
2. Start the game.
3. On the first start PhaseRR shows a screen offering NVIDIA's DLSS file. Click **Download from NVIDIA**.
   That's it: load a world with Phase Shaders and Ray Reconstruction runs, no restart needed.

What happens behind the scenes:

- The jar carries the shim for Windows and Linux (`rr_shim.dll`, `librr_shim.so`) and its binary terms. On
  every start PhaseRR copies the one for your system into `<instance>/config/phaserr/` when it is missing
  there or differs from the one in the jar, and logs what it did. If your "DLL folder" setting points at a
  folder that holds your own shim, that one is used and nothing is copied. To keep your own shim in
  `config/phaserr/`, set `"useBundledShim": false` in `config/phaserr.json`.
- The jar also carries the Iris GPU Profiler (used for bug reports) as a nested mod. If you installed the
  profiler yourself, Fabric loads whichever copy is newer, so keep or remove yours as you like.
- NVIDIA's DLSS files are never in the jar, the repository or a release. The download screen fetches them
  from NVIDIA's official GitHub (https://github.com/NVIDIA/DLSS, DLSS 310.9.16, pinned to commit
  `9981c635`), only after you click Download. Each file's size and SHA-256 are checked before it is saved
  in `config/phaserr/` (or your "DLL folder"). By downloading you accept NVIDIA's DLSS licence, which the
  screen links. The frame generation file (`nvngx_dlssg.dll`, `libnvidia-ngx-dlssg.so.310.9.16`) is a
  checkbox on the same screen.
- "Not now" leaves the game as it is: Ray Reconstruction stays off, and a chat line says so once per
  session. Mod Menu -> PhaseRR opens the download screen again while the file is missing (without Mod
  Menu the screen comes back on every start).

| | Windows | Linux |
|---|---|---|
| RR file | `nvngx_dlssd.dll`, 48,343,664 bytes, SHA-256 `b49435ae...6cee` | `libnvidia-ngx-dlssd.so.310.9.16`, 48,238,232 bytes, `a5d59de1...fb96` |
| Frame generation file | `nvngx_dlssg.dll`, 7,506,544 bytes, `8d59d49b...50c7` | `libnvidia-ngx-dlssg.so.310.9.16`, 7,391,232 bytes, `574839ca...e6f7` |

The full hashes and URLs are in `src/main/java/dev/kim2091/photondlssrr/install/DlssFiles.java`.

### By hand

If the download does not work for you (no internet in the game, a firewall), the screen's "Show me how to
do it by hand" button says the same as this:

1. Download `nvngx_dlssd.dll` from NVIDIA's DLSS GitHub, folder `lib/Windows_x86_64/rel` of
   https://github.com/NVIDIA/DLSS (Linux: `libnvidia-ngx-dlssd.so.<version>` from `lib/Linux_x86_64/rel`).
   For frame generation also take `nvngx_dlssg.dll` (`libnvidia-ngx-dlssg.so.<version>`).
2. Put the files in `<instance>/config/phaserr/`, keeping their names, or set "DLL folder" in the config
   screen to the folder that holds them (for example the SDK's `lib/Windows_x86_64/dev`).
3. Start the game (or load a world if it is already running).

On Linux keep the versioned file names. A "DLL folder" setting that holds a
Windows path (a config copied from a Windows install) is ignored on Linux, and the default folder is used.
On Windows, change "DLL folder" only with the game closed (see the known issue in `docs/CHANGELOG.md`).

Without the shim or the DLL the mod logs why and stays off; the game is unaffected.

Until 0.7.1 the mod was called Photon DLSS-RR (mod id `photon_dlss_rr`, jar
`photon-dlss-rr-<version>.jar`). Remove the old jar when installing PhaseRR; Fabric refuses to start with
both. On its first start PhaseRR copies `config\photon-dlss-rr.json` to `config\phaserr.json` and the
files of `config\photon-dlss-rr\` (the shim and your NVIDIA DLLs, not the NGX logs) to
`config\phaserr\`, and logs what it copied. It never deletes or changes the old file and folder; delete
them yourself once PhaseRR runs. A "DLL folder" setting that names the old folder is pointed at the new
one when every file was copied. Each copy runs only while its new file or folder does not exist yet.

## Licensing

- The mod's own code (the Java source, the GLSL in it, and the C++ source of the shim in `native/`) and
  the mod jar are under the Apache License 2.0 (`LICENSE`). The jar carries `LICENSE` and `NOTICE` in
  `META-INF/`. `NOTICE` also carries NUMOS's NOTICE.
- The compiled `rr_shim.dll` is **not** under Apache-2.0. It contains NVIDIA object code from the NGX
  SDK's `nvsdk_ngx_d.lib` and is distributed only under `licenses/rr_shim-binary-terms.txt`, which keeps
  NVIDIA's protections: no reverse engineering, no modifying or redistributing it or its NVIDIA
  components, no bypassing NVIDIA's limitations, NVIDIA keeps all rights.
- The Linux `librr_shim.so` likewise contains NVIDIA object code, from the SDK's `libnvsdk_ngx.a`, and is
  distributed only under the same `licenses/rr_shim-binary-terms.txt`.
- Since 0.10.0 the mod jar carries both shims as separate files in `phaserr/natives/`, next to
  `rr_shim-binary-terms.txt`; they stay under those terms, not Apache-2.0, and are installed into
  `config/phaserr/` unmodified. The jar also nests the Iris GPU Profiler (Kim2091's own mod) unmodified.
- `nvngx_dlssd.dll`, `nvngx_dlssg.dll` and the Linux `libnvidia-ngx-*.so` libraries are never shipped, in
  the jar, the repository or any release. The mod's download screen fetches them from NVIDIA's own GitHub
  repository after the player clicks Download; the player accepts NVIDIA's licence for them.
- DLSS and Ray Reconstruction by NVIDIA. Uses the NVIDIA DLSS / NGX SDK. NVIDIA, NVIDIA RTX, GeForce RTX
  and DLSS are trademarks and/or registered trademarks of NVIDIA Corporation in the U.S. and other
  countries. This mod is not sponsored or endorsed by NVIDIA.
- The release is free and non-commercial. NVIDIA's licence (Supplement section 4) asks for a notification
  before a commercial release; none is planned.

Details and the licence clauses relied on are in `THIRD-PARTY-NOTICES.md`. Mod Menu -> PhaseRR ->
About shows the version, the NVIDIA attribution and the licence lines.

## Use

Mod Menu -> PhaseRR:

- General: Enabled, RR mode (Auto follows the pack's DLSS-RR Mode), RR preset (see below), Bypass RR
  (A/B against the pack's fallback), Entity motion vectors, Changed-surface mask, Full-window depth, Faster shadow pass, Skip map work
  in shadows (item frames skip their map's state, texture upload and item model in Iris's shadow pass,
  where Iris never draws maps; the frames still cast shadows), Map texture budget and Map updates per
  frame (map updates that resend the same colours are skipped, and at most that many real updates run per
  frame, in turn, with a faster colour conversion, so a room of map art no longer stalls a frame), DLL
  folder.
- Debug: "Run on Save" (Reset RR history, Interop self-test, RR test frame, Clear overlay), Specular
  hit distance, Flip clip Y, Transpose RR matrices, invert jitter X/Y, overlay time, Vulkan validation,
  verbose NGX log, hook pass and guide pass names.
- Status: probe, Iris pass list, RR state, the RR preset in use, whether the hit distance and the
  changed-surface mask are used, render/output size, NGX optimal size, VRAM, and the RR GPU time averaged over the last 240 frames (also
  logged every 10 s).

RR preset (`rrPreset` in `config/phaserr.json`) is the Ray Reconstruction render preset NGX is asked for
when it creates the feature, on both backends. The choices are the ones NGX SDK 310.9.16 lists for Ray
Reconstruction in `nvsdk_ngx_defs_dlssd.h`, with NVIDIA's descriptions:

| Setting   | NGX value | NVIDIA's description                                  |
|-----------|-----------|-------------------------------------------------------|
| `DEFAULT` | 0         | default behaviour, may or may not change after OTA    |
| `D`       | 4         | transformer model                                     |
| `E`       | 5         | latest transformer model                              |
| `F`       | 6         | default model RR2                                     |

`DEFAULT` is the default, so a config without the key behaves as before. Changing the preset re-creates
the feature on the next frame, as a mode change does. If NGX will not create the feature with the chosen
preset, the mod creates it with Default instead, logs a warning and shows the fallback in the "RR preset"
and "RR feature" status lines; it stays on Default until the setting changes.

While Enabled, Entity motion vectors, Full-window depth or Faster shadow pass is on, its button reads "On" and
the feature's live status, for example "On - running" or "On - off: the pack has no RR guides (...)", so a
setting that is on but not running shows it in game; the tooltip has the whole line.

In the pack: Iris shader menu > Post-Processing > DLSS Ray Reconstruction on, and its Mode and Debug
View in the submenu. It runs in the Overworld and the Nether (seen running there in a game log of
2026-11-21, Vulkan backend); the End is not checked yet.

Every line in Status is also written to `logs/latest.log` with the prefix `[PhaseRR]`. NGX writes
its own logs to `config/phaserr/ngx-logs/`.

## Vulkan backend (Iris 1.12)

With Minecraft on its Vulkan backend and the Iris 1.12 build, the mod:

- adds the instance and device extensions NGX names for DLSS-RR (the ones the loader and GPU support), and
  the Vulkan 1.2 `bufferDeviceAddress` feature, to Minecraft's own Vulkan instance and device as they are
  created (mixins into `VulkanInstance` and `VulkanBackend.createDevice`); the log line
  `Vulkan backend: NGX device extensions added to Minecraft's device: ...` lists them;
- initialises NGX on that device, and at the start of the hook pass (default `composite4`), records into
  Minecraft's command buffer: a blit of colortex0's render rectangle (texel rows and columns from 0) into
  RR's colour image, `vkCmdCopyBufferToImage` of SSBOs 2, 3 and 9 into the guide images, NGX's evaluate,
  a blit of RR's output over the whole colortex0 (the side the hooked pass reads), and the handshake into
  SSBO 10 with `vkCmdUpdateBuffer`. Iris's `RenderBackend.sync(ALL_COMMANDS, MEMORY_READ, MEMORY_WRITE)`
  runs before and after, so Iris's barrier tracking covers the mod's commands. Nothing is copied between
  APIs and nothing waits on the CPU per frame.
- recreates RR's images and the NGX feature (after the queue goes idle) when the window, the render scale,
  the RR mode or the RR preset changes, frees them when a dimension or pack has no RR guides, and resets RR's history on
  a pack reload or a teleport.

Frame generation runs on the Vulkan backend too (used in game on Linux; not yet in game on Windows): the mod adds a queue to
Minecraft's graphics family for its present thread, builds DLSS-G's inputs in Minecraft's own command
buffers, skips Minecraft's swapchain acquire and present while it runs, and presents on a child surface
over the game window. It needs the shim from the same build (frame generation ABI 5; an ABI 4 shim runs
without Reflex). With the driver's `VK_NV_low_latency2` the mod adds it and `VK_KHR_present_id` to
Minecraft's device for NVIDIA Reflex (see "Low latency" under "Frame generation"). See "Vulkan backend"
in `docs/FRAME-GENERATION.md`.

Not ported to the Vulkan backend yet, each off with a Status line and a log line: full-window depth, and
the Debug tests that check the OpenGL interop. Entity motion vectors work on both backends (see "The vertex
attribute the mod adds").

## OpenGL backend with Iris 1.12

The same Iris 1.12 jar runs on Minecraft's OpenGL backend too. The mod's Iris 1.12 hook checks the backend
each frame (`GraphicsBackend.isVulkan()`), and on OpenGL it runs the OpenGL interop path that Iris 1.11.7
uses: RR at the start of the hook pass (default `composite4`), with colortex0's GL texture
(`GlTexture.glId()` of the render target side the hooked pass reads) and the GL buffers of SSBOs 2, 3, 9
and 10 (`GlBuffer.handle()` of `IrisRenderingPipeline.getStorageBuffers().getBuffer(i)`), the same buffer
contract and the same handshake. Full-window depth resamples Minecraft's main depth texture after Iris
1.12's final pass, as with 1.11.7. The faster shadow pass runs on both backends.
Status "Backend" says which path runs.

`.\gradlew runVulkanHarness` runs the Vulkan path outside the game: a device made with Minecraft 26.3's
required extensions plus the ones the mixins add, an R11G11B10F colortex0 in `VK_IMAGE_LAYOUT_GENERAL` and
storage buffers in the pack's layout, DLAA, then Performance at another size, then DLAA again, with the
validation layer. It writes `build\harness-vulkan\vk-rr-*.ppm`.

## Frame generation

Mod Menu -> PhaseRR -> Frame Generation: "DLSS Frame Generation" Off (default), Present only, 2x,
3x or 4x. It needs DLSS-RR running and `nvngx_dlssg.dll` in the DLL folder (the SDK's `rel` copy has no
watermark). While it is on, the mod presents through its own Vulkan swapchain and DLSS-G generates frames
between the pack's real frames; menus pass through. "Present only" uses the same path without generated
frames, to compare pacing and input feel with Off. Status shows "Frame generation", "Frame generation
support", "Frame generation inputs" and "Frame generation latency". When it is on but cannot start or stops after an error, the
reason shows once in game as a toast and a chat line. Both backends (the Vulkan backend needs Iris 1.12).
See `docs/FRAME-GENERATION.md`.

Getting a good picture out of it:

- Base frame rate. Generated frames are interpolated between two real frames, so what they can show
  depends on how far the image moves between those. As a rule of thumb: around 30 real fps, fast turns
  smear at the screen edges (most on ultrawide displays) and behind near objects whatever the settings;
  aim for 40 real fps or more, and 60 is comfortable. Lower the RR mode (Performance) or the pack's
  settings before raising the multiplier.
- Multiplier. Start with 2x. At 3x and 4x two of three and three of four displayed frames are
  generated, so interpolation errors are on screen more of the time; use them when the real rate is
  already 40 fps or more and the display is fast enough to show the result.
- Vsync and refresh rate. Use a variable refresh rate display mode if you have one: generated frames
  are paced evenly, and a fixed-rate display can only show them on its own grid, which reads as judder
  (at 4x from 31 fps on a fixed 165 Hz display the present interval wavers by +- 2 ms). With vsync on,
  keep real fps times the multiplier below the refresh rate (on 165 Hz: 82 fps at 2x, 55 at 3x, 41 at
  4x); "Low latency" On or On + Boost caps it there for you (below), else use Minecraft's frame
  limiter. Above it frames queue up and input lags. Vsync off
  avoids the queue and tears instead on a fixed-rate display.
- Latency. Frame generation holds each real frame back by most of a frame interval (m / (m + 1) of it at
  m generated frames), so input feels like the real frame rate at best. "Low latency (Reflex)" (On by
  default; Off, On, On + Boost) keeps the rest short:
  - Vulkan backend, NVIDIA driver with `VK_NV_low_latency2` (the Linux driver has it; 620.85.02 on an
    RTX 5080 lists revision 3): NVIDIA Reflex runs on the mod's swapchain. Its sleep holds each frame at the
    start, before Minecraft reads input, until starting it will not queue it behind the GPU, and the
    frame's markers (simulation, render submit, hand-off to the present thread) go to the driver. On +
    Boost also keeps the GPU clocks up. DLSS-G itself takes no Reflex input through NGX.
  - With vsync on, both settings cap the real frame rate 1 % under refresh / (m + 1) (on 165 Hz: 81.7 fps
    at 2x, 54.5 at 3x, 40.8 at 4x), so the display's queue never fills; this is the cap Reflex's minimum
    interval applies, or a wait of the mod's own without Reflex (OpenGL backend, an older shim, a driver
    without the extension). With vsync off there is no cap.
  - The wait for a free image set now comes before the input poll too (Vulkan backend), so it no longer
    makes the frame's input older.
  - The "Frame generation latency" status line (also on the Frame Generation page, and in the log every
    10 s) gives input to present: input to the hand-off of the frame (measured by the mod), plus hand-off
    to the present of its real frame (measured by the shim); the display's scan-out comes on top. With
    Reflex it adds Reflex's sleep and the driver's own report (game to render end, GPU time). The F3
    entry `phaserr:frame_generation` shows the same in one line; turn it on in the debug options screen
    (F3 + F6).
- The jar and the shim must come from the same build; the Status line says so when they do not. On the
  OpenGL backend 0.9.0's shim still runs, with a warning, but without the fix that tells DLSS-G the size
  of its depth and motion; the Vulkan backend refuses it.
- If generated frames look wrong, the Frame Generation page has "Show FG input" and "Check FG inputs"
  (OpenGL backend only; `docs/FRAME-GENERATION.md`, "Diagnostics").

GPU: 2x needs an RTX 40-series GPU or newer; 3x and 4x (Multi Frame Generation) need an RTX 50-series GPU
(NVIDIA's DLSS-FG Programming Guide). The mod reads `MultiFrameCountMax` from NGX at start: a mode above
the GPU's maximum runs at that maximum, and the "Frame generation" status line names the mode that runs
(for example "X4 (runs as 2x, the GPU's maximum)"). With vsync on, pick a mode whose output rate (real fps
times 2, 3 or 4) stays at or below the monitor's refresh rate; above it the swapchain holds frames back
and generated frames are dropped.

On Linux the swapchain goes where SDL's window lives:

- X11: on the game window, or on a child X11 window over it (window mode Automatic, Game window or Child
  window, as on Windows). The shim opens its own xcb connection.
- Wayland: always on a subsurface of the game's `wl_surface` (desynchronised, empty input region, sized
  with `wp_viewporter` so HiDPI and fractional scales match). The game's own surface belongs to its EGL
  context; a second Vulkan swapchain on it is a protocol error that drops the game's Wayland connection, so
  "Game window" is refused on Wayland and Automatic goes straight to the subsurface. The compositor needs
  `wl_subcompositor` (KDE, GNOME and wlroots compositors have it; gamescope does not).

## What the pack must provide

Iris `bufferObject` declarations, all relative buffers at the pack's RR render scale (one scale for all):

| SSBO | Bytes per pixel | Layout (a plane is render width x height values of 4 bytes, rows of render width) |
|---|---|---|
| 2 | exactly 8 | one value of 8 bytes per pixel: normal xyz and roughness (4 halves) |
| 3 | exactly 8 | plane 0: diffuse albedo RGBA8, plane 1: specular albedo RGBA8 |
| 9 | 8 or more; 12 or more for the hit distance; 16 or more for the changed-surface mask | plane 0: motion (2 halves), plane 1: linear view depth (float), plane 2: specular hit distance (float, blocks, 65504 for sky, 0 for no specular), plane 3: changed-surface mask (float, 0 to 1; 1 where the surface is new this frame); further planes are the pack's own and ignored |
| 10 | fixed 32 bytes (Halton jitter) or 16 bytes (R2 jitter, older packs) | handshake written by the mod into bytes 0 to 15; the size names the pack's jitter sequence (below) |

The guides are written by the compute pass named "Guide pass" (default `composite3_a`), which must run
before "Hook before pass" (default `composite4`). With 8 bytes per pixel in SSBO 9, RR runs without the
hit distance and Status says "Hit distance: no". With 16 or more, plane 3 goes to RR as its
bias-current-colour mask (`pInBiasCurrentColorMask`): where it is 1, RR takes the current colour and keeps
no history, so a block placed or broken or a door switched does not blend its old surface in for a few
frames. It needs the shim of RR ABI 4 (this version's); with an RR ABI 3 shim (0.9.0 and older) RR runs without
the mask and Status says why ("Changed-surface mask: no (...)"). Config: General > Changed-surface mask.
How strongly DLSS-RR honours the mask is not documented in the SDK headers; check it in game.

### Jitter

RR, frame generation and the full-window depth must use the very sub-pixel offsets the pack rasterised
with, so the mod and the pack hold the same sequence, and the size of SSBO 10 says which one:

- **32 bytes: Halton (2, 3) over 72 phases** (Phase Shaders since 2026-12-10, `core/jitter.glsl`). Frame
  counter c uses phase c mod 72, Halton index (c mod 72) + 1, and the offset in render pixels is the Halton
  point minus 0.5. Both sides read a table of the same float bits (`rr/Jitter.java`), so the offsets are
  identical for every Iris frame counter, with no float product of a growing counter. Halton is what DLSS
  is trained on; 72 = 8 x 3^2 is NVIDIA's phase count for render scale 1/3 (the pack's smallest, 32 at
  0.5), and it divides Iris's counter wrap of 720720, so the sequence runs on unbroken across the wrap.
- **16 bytes: the R2-like sequence of older packs**, 0.5 x (frac(a n + 0.5) x 2 - 1) with a = 1.3247179572 and
  1.7548776662, in float. The mod still follows it for such a pack, writes a warning to the log once and
  shows "Jitter: R2 (pack before 2026-12-10: update Phase Shaders ...)" in Status.
- **Any other size**: RR stays off, Status says "off: the pack has no RR guides (buffer 10 is N bytes; this
  mod knows 16 (R2 jitter) and 32 (Halton jitter) ...: update PhaseRR)", and the pack shows its own
  fallback (red corner marker). A mod older than this change accepts only 16 bytes, so with a newer pack it
  stays off the same way ("buffer 10 must be a fixed 16-byte buffer") instead of running RR on offsets the
  pack did not render with.

The Status line "Jitter" shows the sequence in use. `gradlew checkJitter` (part of `check`, so `build`
runs it) proves the table exact and compares SHA-256 digests over counters 0 to 720720 with the pack's
`tools/jitter_table.py --check`.

## Faster shadow pass (voxels kept between frames)

Iris 1.12, OpenGL and Vulkan. A pack that traces a voxel volume built in Iris's shadow pass (Phase Shaders
with Ray Tracing > Voxel Source: Mod (Auto), its default) normally redraws every terrain section the shadow
camera sees, every frame. With this setting on, the pack keeps the volume between frames and Iris's shadow
pass draws only the chunk sections whose voxels must be written again: sections that were rebuilt
(a block changed, a chunk loaded or unloaded), sections the camera's move brought into the volume, sections
with block entities that write voxels (chests, banners), and a slow refresh of every kept section (every
4 s, for weather and season colours). Block entities and entities still draw. The contract (the interop
words in `bufferObject.0`, the handshake, the modes) is Phase Shaders' `docs/design/MOD-VOXELS.md`:

- At the start of each frame (`IrisRenderingPipeline.beginLevelRendering`, before the pack's shadow
  computes) the mod writes the handshake (frame counter, camera block, mode) and the list of sections the
  pack empties: `vkCmdUpdateBuffer` on Minecraft's command buffer on Vulkan, `glNamedBufferSubData` on
  OpenGL.
- Sodium's `RenderSectionManager.updateSectionInfo` tells it which sections changed; during Iris's shadow
  pass it clears the geometry flag of the other sections in Sodium's render lists, so their terrain is
  not drawn.
- Whenever it is unsure (first frame, new shader pipeline, new world, a teleport, a frame without a
  handshake, more than 8192 changed sections) it asks for a full rebuild, which draws everything as
  without the mod. The pack checks the handshake every frame and falls back by itself when it is
  missing or stale.

It acts only on a pack whose `bufferObject.0` has at least 65664 bytes and an Iris custom image
`voxelImg`; anything else leaves the shadow pass untouched. Status "Voxels" says whether it runs, and
"Voxel stats" (also logged every 10 s) counts kept and full frames, sections emptied, drawn and skipped
per frame, and the handshake's CPU time. Iris 1.11.7 is not supported (the pack builds its volume in the
shadow pass there).

## Full-window depth

The pack rasterises into the lower-left render rectangle of the window-sized main depth texture,
shifted by its jitter. Right after Iris's final pass, and before anything injected at the return of
`IrisRenderingPipeline.finalizeLevelRendering`, the mod copies that rectangle into a scratch texture of
the same format and writes the whole main depth from it: window pixel p gets the render sample nearest
to p's unjittered position. Mods that draw after the final pass and hide their effects by comparing
against that depth at window coordinates (Physics Mod's fire and smoke) then line up with the upscaled
image. It runs only below render scale 1.0 and only on frames where the hook found the RR guides. It
assumes the pack jitters its raster with the offsets the mod gives RR ("Jitter" above); a pack with jitter off is off
by up to half a render pixel. Turn it off for a pack that rasterises at the window size.

## The vertex attribute the mod adds

With Iris 1.11.7 and 1.12, on OpenGL and on Vulkan, Iris's ENTITY vertex format (used by `gbuffers_entities`, `gbuffers_block`, their translucent and
shadow variants and the other entity programs) has one more element than Iris's own:

| Name | Type | Index | Content |
|---|---|---|---|
| `at_prevPos` | vec4 (RGBA32_FLOAT) | 9 (offset 56 of 72 bytes) | xyz: the vertex's previous-frame position, in the same space as `gl_Vertex` this frame (camera-relative, camera rotation not applied); w: `2 + (frameCounter mod 256)` when valid, 0 otherwise |

A pack declares `in vec4 at_prevPos;` (or `attribute vec4 at_prevPos;`) and accepts a vertex only when
`abs(at_prevPos.w - (2.0 + float(frameCounter & 255))) < 0.5`. The previous position goes through the
current `gl_ModelViewMatrix` like `gl_Vertex`, and then through the previous camera matrices
(`gbufferPreviousModelView`, `gbufferPreviousProjection`, `previousCameraPosition`) for the previous
screen position. Vertices of parts without history (first frame seen, untracked geometry, "Entity
motion vectors" off, RR not ready) have w = 0. A pack that does not declare the attribute is unaffected.

What the mod tracks (main level pass and, since 0.10.0, the first-person hand pass; never the shadow pass
or GUIs), each keyed by the entity, the block entity's position or the hand pass:

| Geometry | How | Examples |
|---|---|---|
| Model parts (`ModelPart.compile`, vanilla and Sodium's cuboid writer) | each part's pose delta, parts told apart by identity and occurrence | mobs and players (limbs, heads), armour stands, boats, minecarts, arrows, tridents, chests, shulker boxes, bells, the enchanting and lectern books, conduits, banners, decorated pots, skulls, beds, the first-person arm |
| Item submits | pose delta per submit, numbered in submit order | item entities, items in frames and on campfires, held items (third and first person), thrown snowballs and pearls, glints |
| Block model submits (since 0.10.0) | pose delta per submit as the group builds it | a minecart's block, TNT minecarts, the block an enderman holds |
| Custom geometry submits (since 0.10.0) | pose delta per submit as the group builds it | experience orbs, the fishing line, guardian beams, the dragon's death beams, paintings |

Not tracked (w = 0): moving blocks (falling blocks, the blocks pistons push), which Iris draws in its
terrain format, without the attribute; leashes, name tags and sign text, entity shadows, particles; a
part's first visible frame. A part whose origin moved 16 blocks or more since the last frame (a teleport)
has no history; up to 0.9.0 the test was the delta's translation, which also held the part's turn about
the camera and dropped turning parts more than about 30 blocks away.

The hand's arms and items are keyed while `FirstPersonHandsAndItemsRenderer.submitHandsWithItems` runs,
which both the game's hand pass and Iris's (solid and translucent) call. They are drawn with a model-view
matrix MV of their own: the view rotation in the game's pass, which poses the hand with its inverse, and
about the identity in Iris's. The delta is taken in view space and turned back, D = MV^-1 * V_prev *
V_now^-1 * MV with V = MV * pose, with no camera move. A pack reads it like any other vertex and projects
both ends with the hand's own matrices, without the camera delta. Swings, attacks, eating, drawing a bow
and equipping are in the poses and get motion; Iris puts the view bob into the hand's projection matrix,
which has no previous value, so the bob stays out of the motion.

Cost: the attribute makes Iris's ENTITY vertex 72 bytes instead of 56 (+16 bytes per entity vertex in
every entity buffer, the shadow pass included, whether or not RR runs). On the CPU, each tracked part or
submit costs one hash lookup, one 4x4 inverse and two products (28 ns per part on the harness's timing,
`PoseDeltaCheck`, so about 30 us a frame for 1000 parts), and each tracked vertex 12 multiply-adds. Each
part keeps one 4x4 matrix (an entry of about 100 bytes) while it is drawn every frame; entries of parts not
drawn for a frame return to a pool. Status "Entity motion" reports the counts and the CPU time every 10 s.
Iris 1.11.7 binds the input with `glBindAttribLocation` at the element's index; Iris 1.12 matches pack
inputs to format elements by name on both backends, and the log line `Iris 1.12 vertex inputs: at_prevPos at
location ...` says where it went. On the Vulkan backend "RR ready" means NGX is initialised on Minecraft's
device, which happens on the first frame RR runs.

## Offline harness

`.\gradlew runHarness` runs the probe, the interop self-test and the RR test frame on a hidden SDL window
with an OpenGL 3.3 core context, outside the game. It reads `nvngx_dlssd.dll` in place from
`harness_dll_dir` and the shim from `harness_shim_dir` (`gradle.properties`), writes NGX logs and
`rr-test-input.ppm` / `rr-test-output.ppm` to `build\harness\`, and exits non-zero if any step fails.

The harness also drives the real-frame path (DLAA and Performance, 2560x1600 by default; set
`-Dphotondlssrr.harness.width/height/frames` through `JAVA_TOOL_OPTIONS` to change them) on GL objects
shaped like Iris's, once more with colortex0 shaped like an Iris 1.12 render target on Minecraft's
OpenGL backend (every mip level allocated), and once with RR preset E, which must be created without a
fallback.

`.\gradlew runClient -Pautotest` starts a dev client (vanilla, OpenGL) and queues both tests at start-up;
put the shim in `run\config\phaserr\` first. With Iris, Sodium and Fabric API in `run\mods`,
`-PdevIris` applies their access wideners (merged into the untracked `run\dev-iris.accesswidener`) to
the dev game jar, and `-PquickPlay="World"` opens a world from `run\saves`.
