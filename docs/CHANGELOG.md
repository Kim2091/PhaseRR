# Changelog

## 0.10.0

**One-step install: put the jar in `mods`, start the game, click "Download from NVIDIA".**

- The jar carries the shim for Windows and Linux (`rr_shim.dll`, `librr_shim.so`) with its binary terms and
  copies the one for your system into `config/phaserr/` on start when it is missing or differs. A shim in
  your own "DLL folder" is used as it is; `"useBundledShim": false` in `config/phaserr.json` keeps your own
  shim in `config/phaserr/`.
- The Iris GPU Profiler (for bug reports) is nested in the jar. A separately installed copy still works;
  Fabric loads the newer one.
- When NVIDIA's DLSS file is missing, the first start shows a screen that offers to download it, and the
  frame generation file, straight from NVIDIA's GitHub (DLSS 310.9.16, pinned commit, size and SHA-256
  checked before saving). Nothing is downloaded without the click, and NVIDIA's files are still never
  shipped by PhaseRR. "Not now" keeps the game running with Ray Reconstruction off and one chat line per
  session; Mod Menu -> PhaseRR offers the download again. Ray Reconstruction starts on the next world
  load after the download, without a restart: NGX was never started without the file, so nothing has to be
  shut down (the Windows hang below is not touched).
- `gradlew check` runs `checkInstall`, an offline test of the shim copy and the download.
- Built against the public Iris 1.12.3 (with Sodium 0.9.4), the versions players get from Modrinth; the
  start-up warning "built for 1.12.0" is gone there. Every Iris and Sodium class, field and injection
  point the mod uses is the same in 1.12.3 as in the 1.12.0 snapshot (checked with `javap`; 1.12.3 only
  adds `Iris.saveShaderPackConfig`). On the 1.12.0 snapshot the log now says "built for 1.12.3"; RR still
  runs there.

- **Faster shadow pass** (setting "Faster shadow pass", on by default) with shader packs that ask for it,
  such as Phase Shaders 0.3.0: the pack keeps its voxel volume from frame to frame, and the shadow pass
  redraws only the chunk sections that changed (blocks placed or broken, chunks loaded, sections the
  camera's move brings into the volume, sections with chests and other block entities, and every section
  once every 4 seconds). At the start of each frame the mod tells the pack which sections to empty; with
  any other pack, or when the mod cannot write that list, the pack builds its volume as before in the same
  frame. For Iris 1.12 with Sodium 0.9, Vulkan and OpenGL backends (tested in game on Vulkan only). On the
  bench laptop (RTX 5080 Laptop GPU, Vulkan, Ray Reconstruction on) the frame went from 22.0 to 18.1 ms on
  a hill and from 24.4 to 20.2 ms in a village (45 -> 55 and 41 -> 50 FPS); the picture matches at 1:1.
- Removed: the old voxel encoder for Iris 1.11 (full cubes written on the CPU) and its "Voxel budget"
  setting.
- Steadier Ray Reconstruction: the camera jitter now follows the pattern DLSS is trained on, with packs that
  support it. Phase Shaders from 2026-12-10 needs this version.
- Frame generation on Minecraft's Vulkan backend, clearer generated frames, and a low latency option.
- A choice of Ray Reconstruction preset, and motion vectors for the first-person hand, minecart blocks,
  paintings and more.

Tested: Linux in game; Windows with the offline tests on an RTX 5080 Laptop GPU (Ray Reconstruction on
both backends, frame generation 2x, 3x and 4x on OpenGL, Vulkan validation clean).

Known issue (Windows, since 0.8.0): NVIDIA's `NVSDK_NGX_VULKAN_Shutdown1` never returns on Windows. The
mod calls it only on the OpenGL backend when DLL folder, shim folder, Vulkan validation or verbose NGX log
is changed in game, so change those with the game closed (edit `config/phaserr.json`) and restart.

### Shim interfaces

- Frame generation ABI 5 (`FG_SHIM_ABI_VERSION`, `FgNative.ABI_VERSION`): low latency.
  `FG_START_LOW_LATENCY` in `fg_start_info.flags`, the new functions `fg_latency_mode`,
  `fg_latency_sleep`, `fg_latency_marker` and `fg_latency_stats`, and a 14th `fg_stats` value (hand-off
  to the real frame's present). No struct changed. Both backends still run on an ABI 4 shim, without
  Reflex; the OpenGL backend still runs on 0.9.0's (ABI 2).
- Frame generation ABI 4 (`FG_SHIM_ABI_VERSION`, `FgNative.ABI_VERSION`): DLSS-G is created with the
  size of its depth and motion (below), and `fg_start_info.reserved` became `flags`, with
  `FG_START_NATIVE_IMAGES` for the Vulkan backend. No struct changed size (`fg_start_info` is 104 bytes,
  `fg_frame` 528). ABI 3 was used by two unreleased test builds for one change each and is refused.
  - OpenGL backend: runs on ABI 4, and on 0.9.0's shim (ABI 2) without the create fix; the log and the
    "Frame generation" status line then say that DLSS-G is created without its internal size.
  - Vulkan backend: needs ABI 4 and says so on the status line and in chat when another is installed.
- Ray Reconstruction ABI 4 (`RR_SHIM_ABI_VERSION`, `Ngx.ABI_VERSION`): `rr_inputs` ends with the
  bias-current-colour mask (480 bytes). The jar still loads ABI 3 shims (0.9.0's) and then leaves the mask
  unbound; an ABI 4 shim needs this jar.

### Frame generation image quality

See `docs/FRAME-GENERATION.md`, "Input audit". Both backends unless noted.

- DLSS-G is created with the size of its depth and motion inputs. The SDK's Vulkan helper
  `NGX_VK_CREATE_DLSSG` does not pass `RenderWidth`/`RenderHeight` on, so the shim now sets
  `DLSSG.InternalWidth`, `DLSSG.InternalHeight` and `DLSSG.DynamicResolution` itself. Before, DLSS-G did
  not know its guides were smaller than the backbuffer (1720x720 for 3440x1440 at RR Performance).
- `mvecScale` is 1: the motion image is in pixels, as the DLSS-FG guide requires. 0.9.0 sent
  `1 / render size`, which left DLSS-G with almost no engine motion. Debug option
  "FG motion scale 1 / size (0.9.0)" sends the old value for comparison.
- The jitter's Y is negated for DLSS-G's upright images.
- DLSS-G resets whenever RR's history resets (new Iris pipeline or pass list).
- Debug options on the Frame Generation page (OpenGL backend only; on Vulkan they do nothing): "Show FG
  input" (Motion, Depth, GUI, Without GUI) shows an input as DLSS-G gets it; "Check FG inputs" compares the
  motion image with the camera matrices once a second. A "Frame generation inputs" status line lists what
  DLSS-G is handed.
- Offline harness: `FgInputCheck`, a CPU check of frame generation's motion, depth and matrix
  conventions (also runs alone, without a GPU).

### Frame generation latency

See `docs/FRAME-GENERATION.md`, "Low latency". In the first in-game test (Linux, RTX 5080) it ran, but the
driver's sleep stayed near 0 ms; how much latency it saves is not confirmed.

- "Low latency (Reflex)" on the Frame Generation page: Off, On (default), On + Boost.
- Vulkan backend: NVIDIA Reflex through `VK_NV_low_latency2`. The mod adds it and `VK_KHR_present_id` to
  Minecraft's device when the driver has both; the shim creates its swapchain for low latency, marks its
  present queue out of band, and runs the driver's sleep at the start of each frame, before Minecraft polls
  input, with markers for simulation, render submit and the hand-off to the present thread.
- With vsync on, the real frame rate is capped 1 % under refresh / (generated + 1) (81.7 fps at 2x on
  165 Hz), so the swapchain's queue no longer fills: through Reflex's minimum interval, or a wait of the
  mod's own on the OpenGL backend and without the extension.
- Vulkan backend: the wait for a free image set comes before the input poll, so it no longer ages the
  frame's input (with low latency Off too).
- Fixed (second test build): turning frame generation off in the config screen crashed in the driver's
  `vkQueueSubmit2` (a wait on a destroyed semaphore). Teardown now waits until Minecraft has submitted.
- Experimental, environment only: `PHASERR_REFLEX_IDS=1` ties Minecraft's submissions and the real frame's
  present to the Reflex frame id; `PHASERR_REFLEX_OOB=0` or `render` changes how the present queue is
  flagged. The first test showed the Reflex sleep near 0 ms without driver timings.
- "Frame generation latency" status line and log: input to present (input to hand-off plus hand-off to
  the real frame's present), Reflex's sleep and the driver's report. F3 entry `phaserr:frame_generation`
  (turn on in the debug options screen).

### Frame generation on the Vulkan backend

- DLSS Frame Generation (2x, and 3x and 4x multi frame generation) on Minecraft's Vulkan backend with
  Iris 1.12. Used in game on Linux, not yet on Windows. The shim presents from an extra queue the mod adds to Minecraft's
  graphics queue family, on a child window (X11, Windows) or subsurface (Wayland) over the game window;
  Minecraft's own swapchain stays idle while it runs. DLSS-G's inputs are built in Minecraft's command
  buffers on its own device, so nothing is shared between APIs. Motion scale, jitter and reset follow the
  OpenGL path's rules above.
- When frame generation is on but cannot run, the reason shows once in game (a toast and a chat line), not
  only on the Mod Menu status line. A wait for the first DLSS-RR frame shows only after 15 s in a world.

### Multi Frame Generation

- When 3x or 4x is set on a GPU whose `MultiFrameCountMax` is lower (RTX 40-series: 2x only), the "Frame
  generation" status line and the start log name the mode that runs, for example "X4 (runs as 2x, the
  GPU's maximum)". Behaviour is unchanged: the mode was already capped there.
- The README states the GPU requirements (RTX 40-series for 2x, RTX 50-series for 3x and 4x) and the
  vsync caveat for Multi Frame Generation; the mode tooltip says the same.
- Harness: `FrameGenTest` also runs 3x, and checks the multi-frame count query: a generating mode fails
  when NGX reports no `MultiFrameCountMax`, or when it does not generate min(mode, maximum) frames per
  real frame.

### Ray Reconstruction

- Jitter: Halton (2, 3) over 72 phases, the sequence DLSS is trained on, for packs that declare it with a
  32-byte SSBO 10 (Phase Shaders from 2026-12-10). The offsets come from a table of float bits that the pack
  holds too (`rr/Jitter.java`, Phase Shaders' `core/jitter.glsl`), so RR, frame generation (both backends)
  and the full-window depth use exactly the pack's offsets for every frame counter. The older R2-like
  sequence nearly repeated every 3 to 4 frames and lost float precision as Iris's frame counter grew. In a
  replay of real RR frames (NGX, still night scene) the pixels whose RR output follows the jitter by more
  than 4 levels went from 670 to 780 to between 40 and 130 (repeated runs), and above 2 levels from about
  11 000 to about 2 000.
- Mixed versions: a pack with a 16-byte SSBO 10 (older Phase Shaders, other packs) keeps the R2 sequence;
  the mod logs a warning once and Status shows "Jitter: R2 (...)". Any other size turns RR off with the
  reason in Status. A PhaseRR older than this one accepts only 16 bytes, so with the new pack it stays off
  ("buffer 10 must be a fixed 16-byte buffer") instead of running RR on the wrong offsets. README "Jitter".
- `gradlew checkJitter` (part of `check` and of the offline harness): the table is the nearest float to the
  exact Halton values, and SHA-256 digests over counters 0 to 720720 match the pack's.

- RR preset choice: General > RR preset (`rrPreset` in `config/phaserr.json`) picks the Ray
  Reconstruction render preset: Default, D, E or F, the presets NGX SDK 310.9.16 lists for Ray
  Reconstruction. Default stays the default, so existing configs keep their behaviour. Both backends pass
  it at feature creation, and changing it re-creates the feature on the next frame. If NGX will not create
  the feature with the chosen preset, the mod falls back to Default once and says so in the log and in
  Status. The new "RR preset" status line, and the "RR feature" line, show the preset in use.
- Changed-surface mask: a pack whose SSBO 9 has 16 or more bytes per pixel gives a fourth plane, a mask of
  pixels whose surface is new this frame (Phase Shaders' Changed Surfaces: blocks placed or broken, doors,
  trapdoors and gates switched). The mod uploads it like the hit distance and binds it as NGX's
  `pInBiasCurrentColorMask` on Iris 1.11.7, Iris 1.12 on OpenGL and Iris 1.12 on Vulkan. A 12-byte SSBO 9
  leaves it unbound. Config (General): "Changed-surface mask" (on). Status: "Changed-surface mask".
  Frame generation reads only planes 0 (motion) and 1 (depth) of SSBO 9, so the extra plane does not
  change its inputs.

### Entity motion

- Entity motion covers the first-person hand: the arms and held items are keyed while
  `FirstPersonHandsAndItemsRenderer.submitHandsWithItems` runs (the game's and Iris's hand passes), and their
  delta is taken in view space with the hand pass's model-view MV (D = MV^-1 * V_prev * V_now^-1 * MV,
  V = MV * pose), so swings, attacks, eating and drawing a bow get motion vectors. A pack projects both
  ends through the hand's own matrices. The view bob, which Iris puts into the hand projection, is not
  in it. Item numbering runs on through the frame, since Iris submits the hand twice.
- Block model submits (a minecart's block, TNT minecarts, the block an enderman holds) and custom geometry
  submits (experience orbs, the fishing line, guardian beams, paintings) get their pose delta as their
  group is built; custom submits carried a number before but nothing set their delta.
- The teleport test measures how far a part's origin moved (16 blocks) instead of the delta's
  translation, which also held the part's turn about the camera: a mob 100 blocks away turning 30 degrees
  had a translation of about 50 blocks and lost its motion.
- Harness: `PoseDeltaCheck` also checks a part 100 blocks away turning in place.
- README: what entity motion tracks, the hand pass, the CPU and memory cost.

### Other

- Mod icon (`assets/phaserr/icon.png`, source `art/icon.svg`), named in `fabric.mod.json`.
- README: RR runs in the Nether too; the NGX log path is written with forward slashes.
- Harness: a real-frame run with RR preset E, and a fix for a duplicate variable in `VulkanHarness` that
  stopped the harness source set compiling.

## 0.9.0

- Linux support, for DLSS Ray Reconstruction and DLSS Frame Generation. The shim builds on Linux as
  `librr_shim.so` (`native/build.sh`), and NVIDIA's `libnvidia-ngx-dlssd.so.<version>` and
  `libnvidia-ngx-dlssg.so.<version>` go in `config/phaserr/` in place of the DLLs.
- On Linux every NGX call runs on one thread with a 64 MiB stack: NVIDIA's Linux NGX puts about 1 MiB on
  the stack in `NVSDK_NGX_VULKAN_GetFeatureRequirements`, which overflowed the JVM's thread stacks and
  crashed the game with no log.
- OpenGL-backend interop uses opaque file descriptors on Linux (`GL_EXT_memory_object_fd`,
  `GL_EXT_semaphore_fd`).
- Frame generation on Linux presents on the game window or a child window on X11, and on a subsurface
  over the game window on Wayland (never on the game's own surface, which belongs to its EGL context).
  The subsurface follows HiDPI and fractional scales, also when the window moves to another monitor.
- The frame generation shim interface is now version 2 (`fg_start_info` carries the window system and
  the logical window size). A 0.8.0 `rr_shim.dll` still runs Ray Reconstruction with this jar, but frame
  generation needs a rebuilt shim.
- A Windows "DLL folder" path in a config copied from Windows is ignored on Linux, with a warning.
- `licenses/rr_shim-binary-terms.txt` covers `librr_shim.so` as well as `rr_shim.dll`.

## 0.8.0

- Renamed from Photon DLSS-RR to PhaseRR, as the pack is renamed to Phase Shaders; "Photon" is another
  shaderpack's name. Mod id `phaserr` (was `photon_dlss_rr`), jar `phaserr-<version>.jar`, mixin configs
  `phaserr.mixins.json` and `phaserr.irisvk.mixins.json`, translation keys `phaserr.*` under
  `assets/phaserr`, log prefix `[PhaseRR]`. The entrypoint class is `PhaseRr`. The Java package stays
  `dev.kim2091.photondlssrr`, so tools that hook the mod's classes by name (iris-gpu-profiler) keep working.
- The About tab names the pack: "DLSS Ray Reconstruction for Phase Shaders (Iris)."
- `fabric.mod.json` breaks `photon_dlss_rr`, so Fabric names the old jar instead of loading both.
- Config moves to `config/phaserr.json` and the shim and DLL folder to `config/phaserr/`. The first start
  copies `config/photon-dlss-rr.json` and the files of `config/photon-dlss-rr/` (not its NGX logs) there
  and logs it. Nothing is deleted or changed in the old places. Each copy runs only while its new file or
  folder does not exist, and the folder is renamed into place only once every file is in, so a failed
  copy is tried again on the next start. A DLL folder setting that names the old folder is pointed at the
  new one when the folder copy succeeded; any other folder is left as set.
- The offline harness checks the migration with placeholder files ("config migration").
- The pack handshake (SSBOs 2, 3, 9, 10 and the magic values) is unchanged, and no part of it uses the
  mod's name, nor the pack's zip or folder name: the mod never looks at either. Status and tooltip text
  that named ptpack names Phase Shaders. Expected in game: identical image and performance to 0.7.1 (not measured).

## 0.7.1 (first public alpha)

- Licensing: the mod's own code (Java, its GLSL, the C++ source of `native/`) is under the Apache License
  2.0 (`LICENSE`), with `NOTICE` (which also carries NUMOS's NOTICE). `fabric.mod.json` says
  `"license": "Apache-2.0"`. The compiled `rr_shim.dll` contains NVIDIA NGX SDK object code and is not
  under Apache-2.0: it ships only under `licenses/rr_shim-binary-terms.txt`. `nvngx_dlssd.dll` and
  `nvngx_dlssg.dll` are never shipped. `THIRD-PARTY-NOTICES.md` quotes the NVIDIA RTX SDKs licence clauses
  this relies on.
- The jar carries `META-INF/LICENSE` and `META-INF/NOTICE` and no NVIDIA material.
- Config screen: a new About tab shows the mod's version, the NVIDIA attribution ("DLSS and Ray
  Reconstruction by NVIDIA. Uses the NVIDIA DLSS / NGX SDK."), NVIDIA's trademarks as text, and the licence
  lines.
- The start-up log line names the version, the NVIDIA attribution and the licence split.
- No rendering change. Expected in game: identical image and performance to 0.7.0 (not measured).

## 0.7.0 (unreleased)

- Iris 1.12 is now the main target. DLSS-RR runs with Iris 1.12 on Minecraft's OpenGL backend, through the
  same OpenGL interop path as Iris 1.11.7 (own Vulkan device on the GL GPU, shared images and semaphores).
  The Iris 1.12 composite hook (the start of the hook pass, default `composite4`) checks the backend every
  frame with Iris's `GraphicsBackend.isVulkan()`: Vulkan goes to the 0.6.0 path in Minecraft's device, OpenGL
  to the interop path, so one Iris 1.12 jar works on either backend. On OpenGL the hook reads colortex0's GL
  texture from the Iris render target's renderpearl texture (`GlTexture.glId()`, the side the hooked pass
  reads) and SSBOs 2, 3, 9 and 10 from `IrisRenderingPipeline.getStorageBuffers().getBuffer(i).buffer()`
  (`GlBuffer.handle()`), checks the same contract plus the buffer sizes, and hands the frame to the same
  `RrRuntime.runFrame` as Iris 1.11.7. Status "Backend" says which path runs; the log line `RR: off: Iris
  1.12.0... runs on OpenGL; this build's OpenGL path needs Iris 1.11.7` is gone.
- Full-window depth works with Iris 1.12 on OpenGL: a mixin into Iris 1.12's
  `IrisRenderingPipeline.finalizeLevelRendering`, right after `renderFinalPass`, resamples Minecraft's main
  depth texture as with 1.11.7. On Vulkan it is still off.
- Entity motion vectors work with Iris 1.12 on both backends. `at_prevPos` is added to Iris 1.12's ENTITY
  vertex format (its `<clinit>` builds the formats in the same order as 1.11.7, ENTITY second) and Sodium's
  entity cuboids get it through Iris 1.12's `ModelToEntityVertexSerializer` (same `serialize(JJI)V`); both
  mixins now apply with either Iris build. Iris 1.12 binds a pack input to the format element of the same
  name on OpenGL and Vulkan; a check after `WorldShaderTransformer.attributes` logs where `at_prevPos` went
  (`Iris 1.12 vertex inputs: at_prevPos at location ...`) and warns in Status when it does not read the
  element. On Vulkan, entity motion waits for NGX to be ready on Minecraft's device.
- Iris 1.12's ENTITY_GLINT_SPECIAL format copies ENTITY's elements, so it has `at_prevPos` too (before
  `UV3`). Its vertices get w = 0 unless they are built inside a tracked part.
- Still off with Iris 1.12, with a Status line: voxel upload on both backends, and on Vulkan full-window
  depth, frame generation and the Debug interop tests. Frame generation and the Debug tests run on Iris
  1.12's OpenGL backend as on 1.11.7, not tested in game.
- Config screen: Enabled, Entity motion vectors, Full-window depth and Voxel upload show the live status on
  their button while on ("On - running", "On - off: <reason>", "On - press Save" for an unsaved change), and
  the whole status line in the tooltip, read every frame.
- Iris 1.11.7 is unchanged: the same mixins and the same OpenGL path. The mixin gate's Iris 1.11.7-only list
  loses the ENTITY format and serializer mixins, which now apply with both builds.
- Harness: one more real-frame run with colortex0 shaped like an Iris 1.12 render target on Minecraft's
  OpenGL backend (every mip level allocated with `glTexImage2D`, as Minecraft's `GlDevice` does): pass.
- Not tested in game. Expected on Iris 1.12 OpenGL: the same image and RR GPU time as on Iris 1.11.7 (the
  harness measured 2.6 ms for Performance 1280x800 -> 2560x1600 on both texture shapes).

## 0.6.2 (unreleased)

- Map art no longer stalls a frame when many maps update at once. A map texture that is due for an update
  (`MapTextureManager.MapInstance.updateTextureIfNeeded`) converts all 16384 pixels through
  `MapColor.getColorFromPackedId` and `NativeImage.setPixel`, then uploads the image. Only two things mark
  a map due on the client: every `ClientboundMapItemDataPacket` (`ClientPacketListener.handleMapItemData`
  calls `MapTextureManager.update`, which forces an update even when the packet only moves a marker or
  resends the same colours) and a new `MapItemSavedData` object for the map id. The server resent batches
  of 128-297 maps every 2.5-5 s (on a vanilla server a player's `HoldingPlayer` entry starts with the whole
  map dirty, so each re-add resends all 16384 colours), and each batch cost 25-54 ms of "LevelExtractor:
  visible entities"; the uploads themselves were under 2 ms. The 0.6.1 shadow-pass skip does not cause
  these: map instances are only dropped on a level change, and the samples now land in the main pass
  because it is the first to prepare each map. Now, with Minecraft-side mixins that work the same on
  OpenGL and Vulkan, with or without Iris:
  - An update whose colours equal the last uploaded ones (a byte compare against a copy, about 0.3 us)
    ends at once: no conversion, no upload, no budget, no delay.
  - At most "Map updates per frame" (default 16) maps update per frame. A map over budget keeps its last
    texture and stays due; the oldest waiting maps get the next frame's slots, so every map updates within
    a few frames of a burst.
  - A map that has never uploaded always uploads when drawn outside item frames (in the hand, GUI). In item
    frames up to three times the budget of them may upload over it per frame; the rest draw no map until
    their turn, which is a blank frame for a frame or two instead of an unwritten texture.
  - The conversion reads a 256-entry table of vanilla's colours and writes the image memory directly
    (offline: 100-186 us per map for vanilla's loop, 6-10 us for the table). The pixels are identical to
    vanilla's.
- Config `mapTextureBudget` (General: "Map texture budget", on by default) and `mapUpdatesPerFrame` (0: no
  limit), both live. Status and the log say what is on (`Map texture budget: ...`); every 10 s with map
  activity the log gets a `Map textures in the last 10 s: ...` line (updated, skipped as unchanged, held,
  not drawn yet, waiting).
- Not measured in game. Expected: the periodic map-art spikes in "LevelExtractor: visible entities" go
  away (resent maps are skipped); maps whose colours really change during a burst show them a few frames
  later.

## 0.6.1 (unreleased)

- Item frames holding maps cost less CPU in Iris's shadow pass, with the same image. Iris cancels every map
  draw in that pass (its `MapRendererMixin`), yet the pass still built each framed map's render state,
  prepared (and, after a map update, uploaded) its 128x128 texture and resolved the map item's model.
  While `ShadowRenderingState.areShadowsCurrentlyBeingRendered()` is true, `ItemFrameRenderer` now skips
  `MapRenderer.extractRenderState` and the map item's `ItemModelResolver.updateForNonLiving`; the map id
  stays set, so the frame still gets its map-frame model and casts the same shadow. Invisible frames that
  hold only a map (no custom name, not burning) draw nothing in the shadow pass and are left out of its
  extraction (`EntityRenderDispatcher.shouldRender` returns false there). A map state without a texture
  draws nothing. The main pass is unchanged. The mixins target Minecraft classes and read the same Iris
  flag on Iris 1.11.7 and 1.12, so they apply with either build (and not without Iris).
- Config `shadowMapFrames` (General: "Skip map work in shadows"), on by default, live. Status and the log
  say whether it is on (`Shadow map frames: ...`).
- Not measured in game. Expected: part of the "shadow entity extraction" CPU time and most of the
  "(texture upload)" count in "shadow entities" go away in rooms full of map art.

## 0.6.0 (unreleased)

- Vulkan backend (milestone 1): with Minecraft 26.3 on its Vulkan backend and the Iris 1.12 build, DLSS-RR
  runs in Minecraft's own Vulkan device and command buffer, at the same point of the frame as on OpenGL
  (the start of the hook pass, default `composite4`). colortex0's render rectangle is blit into RR's
  colour image, SSBOs 2, 3 and 9 are copied into the guide images with `vkCmdCopyBufferToImage`, NGX
  evaluates, RR's output is blit over colortex0 and the handshake goes into SSBO 10 with
  `vkCmdUpdateBuffer`; Iris's `sync(ALL_COMMANDS, MEMORY_READ, MEMORY_WRITE)` brackets it. No copies
  between APIs, no CPU waits per frame. Resize, render scale and mode changes recreate the images and the
  feature; pack reloads and teleports reset RR's history; a dimension without RR guides frees them.
- NGX's instance and device extensions (those supported) and the Vulkan 1.2 `bufferDeviceAddress`
  feature are added to Minecraft's Vulkan instance and device as they are created. The log names them
  (`Vulkan backend: NGX ... extensions added to Minecraft's ...`).
- Off on the Vulkan backend for now, each with a Status and log line: voxel upload (SSBO 0 is not
  written; the pack keeps its own voxels), full-window depth, entity motion vectors with Iris 1.12, frame
  generation, and the OpenGL interop tests in Debug ("Reset RR history" works). Iris 1.12 on the OpenGL
  backend: RR is off with a Status line; the OpenGL path stays on Iris 1.11.7.
- One jar for both Iris builds: a mixin config plugin applies the Iris 1.11.7 mixins only without Iris's
  Vulkan backend and the new Iris 1.12 config (`photon_dlss_rr.irisvk.mixins.json`) only with it. The
  Iris 1.12 half is its own source set, compiled against the 1.12 jar (`iris_vulkan_dir`). The Iris
  recommendation is widened to `>=1.11.7 <1.13`.
- OpenGL path: unchanged in behaviour. `Ngx.Inputs` takes any `Ngx.Image` (the GL path's `SharedImage`
  is one), and the per-present hook skips the Iris 1.11.7 checks when Iris 1.12 is loaded.
- `gradlew runVulkanHarness`: the Vulkan path on a device made with Minecraft's required extensions plus
  NGX's, with Iris-shaped objects (R11G11B10F colortex0 in GENERAL, planar guide buffers), DLAA 1920x1080,
  Performance 1280x720 -> 2560x1440, DLAA again, validation on: all pass, 0 validation errors, output mean
  within 2% of the input. Measured RR GPU time on the RTX 5080 Laptop (harness, three runs, validation on): 4.8 to 15 ms
  average DLAA 1080p, 2.7 to 6.3 ms Performance 1440p; the spread follows the laptop's load and clocks
  between runs. The OpenGL harness measured 2.7 ms for Performance 1280x800 -> 2560x1600 in the same
  session. Not measured in game.

## 0.5.1 (unreleased)

- Voxel upload: the interop words are `bufferObject.0` (was 13), since newer Iris builds take buffer
  numbers 0 to 12 only (ptpack docs/design/MOD-VOXELS.md). A pack whose buffer 0 is not a fixed
  128-byte buffer (an older ptpack, where it holds the cloud state) leaves the feature off, and
  Status and the log say why. An older mod with a newer pack finds no buffer 13 and stays off too.

## 0.5.0 (unreleased)

- Voxel upload (milestone 1 of ptpack's docs/design/MOD-VOXELS.md): for a pack that declares the Iris
  custom image `modVoxelImg` (R32UI, size^3) and the 128-byte `bufferObject.13` (ptpack with Voxel
  Source: Mod (Auto)), the mod keeps the static terrain cells of the voxel volume in that image and
  writes a voxel handshake into words 8 to 15 of the buffer. It reads the pack's description (magic,
  version, volume size, albedo correction, cell kinds) from words 0 to 7 once per pipeline.
- Cells: the class id is Iris's own block state id (`WorldRenderingSettings.getBlockStateIds()`, the id
  the shadow pass gets as `mc_Entity`); the albedo is the mean of the face's texture tile times its tint,
  computed on the GPU from the block atlas with the sampler Iris binds in the shadow pass, the same taps,
  albedo correction and RGB565 encoding as the pack. Blocks with no visible face get no cell. This
  version writes full opaque cubes only (the kinds the pack asks for).
- Change tracking: block updates, section and range rebuilds, chunk loads and unloads (mixins into
  `ClientLevel`) mark sections dirty; when the camera block moves, the sections under the cells that
  enter the toroidal volume are re-uploaded first; a teleport clears the image and fills it again. A CPU
  cache covers the volume plus one section, encoding is capped per frame, and the handshake reports
  "complete" only when nothing waits for upload.
- The upload runs at the head of `IrisRenderingPipeline.renderShadows` as one compute dispatch; the GL
  state it touches is put back.
- Config (General): "Voxel upload" (on) and "Voxel upload budget (ms)" (2.0). Status: "Voxels" and,
  every 10 s, "Voxel upload" (cached, waiting and building sections, sections uploaded and encoded per
  frame, CPU time per frame, appearances).

- DLSS Frame Generation (DLSS-G through NGX on the mod's Vulkan device), with Multi Frame Generation.
  Off by default. While it runs, the mod presents through its own Vulkan swapchain from a native
  present thread in the shim instead of `SDL_GL_SwapWindow`; each frame's final colour, HUD-less colour,
  a UI image and the pack's depth and motion go to DLSS-G, and generated frames are paced evenly between
  real frames. Design, licence check and test results: `docs/FRAME-GENERATION.md`.
- Config: a "Frame Generation" category (its own `frameGeneration` section in the config file): DLSS
  Frame Generation (Off, Present only, 2x, 3x, 4x), Protect the HUD, Swapchain window, and debug toggles
  for motion X/Y, clip Y and the jitter. Status: "Frame generation" (presented, real and generated fps,
  present interval spread, DLSS-G GPU time, latency to ready, dropped frames) and "Frame generation
  support" (what NGX reports, including `MultiFrameCountMax`).
- Menus, frames without a level and frames without the pack's RR guides pass through 1:1.
- Needs `nvngx_dlssg.dll` in the DLL folder next to `nvngx_dlssd.dll`, and the rebuilt `rr_shim.dll`
  (new `fg_*` functions, `FG_SHIM_ABI_VERSION` 1; the RR ABI is unchanged).
- The Vulkan device now has a second queue for the present thread and the surface and swapchain
  extensions; NGX calls in the shim are serialised by one mutex.
- Harness: `FrameGenTest` drives Present only, 2x and 4x on the harness window at 35 fps.

## 0.4.1 (unreleased)

- Full-window depth: right after Iris's final pass the mod resamples the pack's render rectangle of
  the main depth texture over the whole window. Window pixel p gets the depth of the render sample
  nearest to p's unjittered position (the pack's R2 jitter of that frame), which is where the
  upscaled image shows that surface; values are copied, never filtered. Effects drawn after the
  final pass that hide themselves by comparing against that depth at window coordinates (Physics
  Mod's fire and pixelated or volumetric smoke) are then hidden behind walls at any render scale.
- It runs at the instruction after `FinalPassRenderer.renderFinalPass` in
  `IrisRenderingPipeline.finalizeLevelRendering`, so before every injection at that method's return
  whatever the mixin priorities. Only below render scale 1.0, and only on frames where the hook found
  the pack's RR guides (also with Bypass RR). Minecraft clears the main depth before the vanilla hand
  pass and before the GUI, so nothing later reads the old layout.
- Config (General): "Full-window depth" (on). Status: "Full-window depth" with sizes, scratch
  memory and GPU time (GL timestamps, average of the last 240 frames, logged every 10 s).
- Harness: `DepthUpscaleCheck` checks every window pixel against the nearest render texel for
  DEPTH32, DEPTH32F and DEPTH24 at scales 0.5, 0.667, 0.58 and 0.333 with the pack's jitter, checks
  that the GL state it touches is put back, and times it at 2560x1600 and scale 0.5.

## 0.4.0 (unreleased)

- Entity motion vectors: Iris's ENTITY vertex format gains a tenth element, `at_prevPos` (vec4, 72
  bytes per vertex instead of 56). For every model part and item drawn by an entity or block entity
  in the main level pass, the mod keeps the part's pose of the previous frame and writes each vertex's
  previous-frame position (xyz, in the draw's vertex space) and a frame tag (w = 2 + frameCounter mod
  256; 0 when the part has no history) into it. A pack reads it to give DLSS-RR per-part motion for
  mobs, players, item entities, held items, chests, signs and other block entities, boats and
  minecarts. Both entity vertex paths are covered: vanilla `BufferBuilder.addVertex` and Sodium's
  cuboid writer through Iris's `ModelToEntityVertexSerializer`.
- Not tracked (w = 0, the pack keeps camera motion): an entity's first visible frame, the hand, GUIs,
  the shadow pass, custom geometry (leashes), block-format entity parts (falling blocks), particles and
  anything not posed by a `ModelPart` or item submit (Physics Mod cloth and soft bodies).
- A pack that does not declare `at_prevPos` is unaffected: Iris binds only the attributes a program
  declares.
- Config (General): "Entity motion vectors" (on). Off, or with RR not ready, every vertex gets w = 0.
- Status: "Entity vertex format" (elements, size, index and offset of `at_prevPos`) and "Entity
  motion" every 10 s (parts and items tracked per frame, without history, keys, vertices with history,
  CPU time of the pose deltas, level frames per presented frame).
- Harness: `PoseDeltaCheck` checks the delta on 500 random part poses and the cases without history,
  and times 1000 parts per frame.

## 0.3.1 (unreleased)

- Fix: RR no longer fails on its first frame with "GL import of rr-color failed: GL_INVALID_OPERATION,
  framebuffer status 0x8cd5" when other GL code (Iris, Distant Horizons or another mod) has left a GL
  error pending. The shared-image import clears such errors first and logs them as a warning.
- After a frame error RR retries once the shaderpack reloads or the frame size changes, as well as on
  Save in the config screen, and logs one line per retry.
- Harness: the first real-frame test starts with a GL error pending, like in game.

## 0.3.0 (unreleased)

- Specular hit distance: when the pack's SSBO 9 has 12 or more bytes per pixel, its third plane (float
  hit distance in blocks, 65504 for sky, 0 for no specular) goes into a new R32F shared image and to
  NGX as `pInSpecularHitDistance`, so RR computes its own motion for reflections. Planes after the
  third are the pack's and are ignored. SSBO 9 with 8 bytes per pixel still works, without the hit
  distance. Status shows "Hit distance: yes" or "no" with the reason.
- With the hit distance NGX also gets `pInWorldToViewMatrix` (Iris's gbufferModelView times a
  translation from a world anchor to the camera) and `pInViewToClipMatrix` (Iris's unjittered
  gbufferProjection, clip Y negated by default). The anchor is the camera position when the feature
  is created or history resets, and moves to the camera, with a history reset, once the camera is
  more than 4096 blocks from it.
- Config (Debug): "Specular hit distance" (on), "Flip clip Y" (on), "Transpose RR matrices" (off), all
  live.
- `rr_shim` ABI 3: `rr_inputs` gains `specular_hit_distance`, `world_to_view` and `view_to_clip`
  (448 bytes). The mod refuses a shim with any other ABI.
- Harness: the real-frame tests use the pack's five-plane SSBO 9 with a hit distance plane and a moving
  camera, a third test runs without the hit distance, and a CPU check covers the matrices.

## 0.2.0 (unreleased)

- DLSS-RR on real Iris frames: a mixin runs before the composite pass named in the config (default
  `composite4`). It copies the render sub-rectangle of colortex0 and the pack's guide SSBOs (2 normals +
  roughness, 3 diffuse/specular albedo, 9 motion/depth) into the shared images, runs RR on the GPU
  between two semaphores, copies the full-resolution output over colortex0 and writes a 16-byte
  handshake into SSBO 10. The pack shows its fallback whenever the handshake is missing.
- Render size and scale come from the pack's SSBO 2; the RR mode follows it (Auto) or is set by hand,
  with a status warning on a mismatch. NGX's optimal and accepted render sizes are logged.
- History resets on pack reload, dimension change, resize, mode change, a camera jump of more than 16
  blocks, after Bypass RR, and from "Reset RR history".
- RR GPU time from Vulkan timestamps, averaged over the last 240 frames, in Status and every 10 s in
  the log.
- Config: RR mode, Bypass RR, invert jitter X/Y, hook pass and guide pass names.
- Fails closed: missing guides, a different Iris layout or any NGX/Vulkan error turns RR off with a
  status line; the hook never stops Iris.
- `rr_shim` ABI 2: `rr_optimal_range`.
- Harness: real-frame tests (DLAA and Performance at 2560x1600) through the same path, on immutable
  SSBOs like Iris's.

## 0.1.0 (unreleased)

- Probe on the first OpenGL frame: GL renderer, the four GL external-object extensions, the GL device
  UUID, a private Vulkan instance and the Vulkan device whose UUID matches GL.
- Interop self-test: GL clears one shared image, Vulkan clears a second and copies half of the first into
  it, GL reads it back. Both semaphore directions and both memory imports are checked.
- RR test frame: DLSS-RR in DLAA mode at 640x360 on 32 frames of a noisy constant-albedo scene, with
  noise and GPU time measured and the input and output drawn in the top-left corner.
- `rr_shim.dll`: a C ABI over NGX Vulkan DLSS-RR, built against a local SDK through `NGX_SDK_DIR`.
- Cloth Config screen through Mod Menu with live settings, debug actions and a Status page.
- Offline harness (`gradlew runHarness`) that runs the same code outside the game.
