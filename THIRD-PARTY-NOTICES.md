# Third-party components

This repository holds only first-party source, plus the Gradle wrapper. Nothing NVIDIA-owned is
checked in or copied into the mod jar. The only shipped files that hold NVIDIA material are the compiled
shim, `rr_shim.dll` on Windows and `librr_shim.so` on Linux (see below). Each component below is resolved from a path supplied at build time, taken
from the game's own classpath, or loaded from the user's machine at runtime.

## The project's own licence

- The mod's own code is under the Apache License 2.0 (`LICENSE`, SPDX `Apache-2.0`): the Java source, the
  GLSL in the mod's source, the C++ source of the shim in `native/`, and the mod jar. `NOTICE` (Copyright
  2026 Kim2091 (Sparkles)) carries the attribution notices, NUMOS's NOTICE among them (NUMOS and this mod
  have the same author). The jar holds `META-INF/LICENSE` and `META-INF/NOTICE`, as Apache-2.0 §4(a) and
  §4(d) ask of every copy.
- The Apache License covers no NVIDIA material. The compiled `rr_shim.dll` contains NVIDIA object code
  and is distributed only under `licenses/rr_shim-binary-terms.txt` (see the next section). The Apache
  License on the shim's source grants no rights in the NVIDIA SDK; whoever builds the shim links
  `nvsdk_ngx_d.lib` under their own NVIDIA RTX SDKs licence.
- The release is a free, non-commercial alpha. Supplement §4 (notify NVIDIA before a commercial release)
  applies before any commercial release; there is none.

## NVIDIA NGX SDK / DLSS SDK (including DLSS Ray Reconstruction and Frame Generation): proprietary, not included

`nvsdk_ngx*.h`, `nvsdk_ngx_d.lib` and `nvngx_dlssd.dll` are NVIDIA proprietary
(`LicenseRef-NvidiaProprietary`, Copyright (c) NVIDIA CORPORATION & AFFILIATES), licensed under the
"NVIDIA RTX SDKs LICENSE" (version of March 14, 2024; `LICENSE.txt` in https://github.com/NVIDIA/DLSS,
git blob `80756566d773cdac55179c5ae16c4495df7f73b5`).

- The native shim (`native/`) is compiled against the SDK headers and links `nvsdk_ngx_d.lib` from the
  path given in the `NGX_SDK_DIR` CMake cache variable. The SDK is not in this tree.
- `nvngx_dlssd.dll` is supplied by the user in their own config folder
  (`<gamedir>/config/phaserr/`, or the folder set in the mod's config screen). NGX is pointed at
  that folder through `NVSDK_NGX_FeatureCommonInfo::PathListInfo`. The DLL is never copied by the build.
- The mod was called Photon DLSS-RR until 0.7.1. On its first start PhaseRR copies the files the user
  installed in `<gamedir>/config/photon-dlss-rr/` to `<gamedir>/config/phaserr/`, inside the user's own
  config folder, so an installed `rr_shim.dll` and the user's own NVIDIA DLLs keep working. This is the
  installation copy that section 3b of `licenses/rr_shim-binary-terms.txt` allows. The files are copied
  unmodified and never sent anywhere, the old ones are never deleted, and nothing NVIDIA-owned is shipped.
- The built `rr_shim.dll` contains object code from `nvsdk_ngx_d.lib` (statically linked, see
  `native/CMakeLists.txt`). The Linux `librr_shim.so` likewise contains object code from the SDK's
  `libnvsdk_ngx.a` (from `lib/Linux_x86_64` of the same SDK and licence) and is treated the same way
  throughout this section. It also links libstdc++ and libgcc statically, which the GCC Runtime Library
  Exception allows with no conditions on the binary's licence. It is distributed as a separate file next to the jar, under
  `licenses/rr_shim-binary-terms.txt` only, never under Apache-2.0. Since 0.10.0 the mod jar carries
  both shims as separate, unmodified files in `phaserr/natives/`, with `rr_shim-binary-terms.txt` next to
  them; on start the mod copies the one for the running system into `<gamedir>/config/phaserr/`. That copy
  is the installation that section 3b of the terms allows, and the shim is still only offered as part of
  the mod, never on its own (§4b below).
- `nvngx_dlssd.dll` and `nvngx_dlssg.dll`, and the Linux `libnvidia-ngx-dlssd.so.*` and
  `libnvidia-ngx-dlssg.so.*`, are never shipped: not in the jar (the build excludes them), not in the
  repository, not in any release asset. Users get them from NVIDIA.
- The download screen (since 0.10.0, `install/DlssFiles.java`, `install/DlssDownloader.java`): when the
  RR file is missing, the mod offers to fetch the files for the player from NVIDIA's own public repository,
  https://github.com/NVIDIA/DLSS, at the commit of tag v310.9.16
  (`9981c6350dc58c0ce21f024fd65e31e851c31689`, `lib/<platform>/rel/`; the files are plain git blobs
  there, not Git LFS, so they come from `raw.githubusercontent.com`). Nothing is fetched before the
  player clicks "Download from NVIDIA"; the screen says the file comes straight from NVIDIA, its size,
  and that downloading means accepting NVIDIA's licence, with a link to `LICENSE.txt` at that commit and
  the licence's age-of-majority condition. Each file's size and SHA-256 are pinned in the mod and checked
  before the file is saved under its NVIDIA name; a file that fails is deleted. The bytes go from
  NVIDIA's server to the player's disk; PhaseRR and its author never host, mirror or pass on the files.
  The player is then the one who obtains and installs the SDK files from NVIDIA (§1a, "Install and use
  the SDK"), as with the manual way.
- The DLSS-RR Integration Guide §4.2 (quoted below) says the SDK's dev and rel DLLs must not be
  "included or distributed in any public release" and that a distributable DLL comes from NVIDIA. PhaseRR
  includes and distributes none; the download screen only automates the player's own download from
  NVIDIA's public repository. A licence question can go to nvidia-rtx-license-questions@nvidia.com
  (licence §19).
- No NVIDIA check, signature verification or other technical limitation is bypassed. NGX loads and
  verifies the feature DLL itself.
- On Minecraft's Vulkan backend (Iris 1.12) the same shim initialises NGX on Minecraft's own Vulkan
  device instead of the mod's. The mod adds to Minecraft's instance and device only the extensions NGX
  itself reports through `NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements` and
  `NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements` (plus the `bufferDeviceAddress` feature that
  `VK_KHR_buffer_device_address` needs). That is NGX's documented integration path, not a bypass; NGX
  still loads and verifies `nvngx_dlssd.dll` itself. The shim and its ABI are unchanged; no SDK file is
  added, copied or modified.
- DLSS Frame Generation (`nvsdk_ngx_helpers_dlssg_vk.h`, `nvngx_dlssg.dll`) is part of the same DLSS SDK
  under the same licence. The shim's frame generation half (`native/src/fg_shim.cpp`) is compiled against
  the SDK headers; `nvngx_dlssg.dll` is supplied by the user next to `nvngx_dlssd.dll` and is never copied
  by the build. The mod only reads the multi-frame limit NGX reports (`MultiFrameCountMax`). The DLSS-FG
  Programming Guide adds no use restriction on frame generation; its development DLL draws the watermark
  "DLSSG SDK - DO NOT DISTRIBUTE - CONTACT NVIDIA TO OBTAIN DLLs FOR YOUR TITLE". The clauses below apply
  to it unchanged; `docs/FRAME-GENERATION.md` quotes them again for this feature.

Clauses that matter, quoted from that licence:

- §1: "NVIDIA hereby grants you a non-exclusive, non-transferable license, without the right to
  sublicense (except as expressly provided in this license) to: a. Install and use the SDK, b. Modify and
  create derivative works of sample source code delivered in the SDK, and c. Distribute any software and
  materials within the SDK, other than developer tools provided for your internal use, as incorporated in
  object code format into a software application subject to the distribution requirements indicated in
  this license."
- §2: "a. An application must have material additional functionality, beyond the included portions of
  the SDK. b. The following notice shall be included in modifications and derivative works of source code
  distributed: “This software contains source code provided by NVIDIA Corporation.” c. You agree to
  distribute the SDK subject to the terms at least as protective as the terms of this license, including
  (without limitation) terms relating to the license grant, license restrictions and protection of
  NVIDIA’s intellectual property rights. ... d. You agree to notify NVIDIA in writing of any known or
  suspected distribution or use of the SDK not in compliance with the requirements of this license, and
  to enforce the terms of your agreements with respect to the distributed portions of the SDK."
- §4(a): "You may not reverse engineer, decompile or disassemble, or remove copyright or other
  proprietary notices from any portion of the SDK or copies of the SDK."
- §4(b): "Except as expressly provided in this license, you may not copy, sell, rent, sublicense,
  transfer, distribute, modify, or create derivative works of any portion of the SDK. For clarity, you may
  not distribute or sublicense the SDK as a stand-alone product."
- §4(c): "Unless you have an agreement with NVIDIA for this purpose, you may not indicate that an
  application created with the SDK is sponsored or endorsed by NVIDIA."
- §4(d): "You may not bypass, disable, or circumvent any technical limitation, encryption, security,
  digital rights management or authentication mechanism in the SDK."
- §4(e): "You may not use the SDK in any manner that would cause it to become subject to an open source
  software license. As examples, licenses that require as a condition of use, modification, and/or
  distribution that the SDK be: (i) disclosed or distributed in source code form; (ii) licensed for the
  purpose of making derivative works; or (iii) redistributable at no charge."
- §8.1: "NVIDIA reserves all rights, title and interest in and to the SDK not expressly granted to you
  under this license."
- Supplement §1: "the DLSS SDK, NGX SDK ... are licensed for you to develop applications only for their
  use in systems with NVIDIA GPUs."
- Supplement §4: "You are required to notify NVIDIA prior to commercial release of an application
  (including a plug-in to a commercial application) that incorporates, or is based on, the DLSS SDK".
- Supplement §7.1(b): "For applications that incorporate the DLSS SDK or NGX SDK or portions thereof, you
  must attribute the use of the applicable SDK and include the NVIDIA Marks on splash screens, in the
  about box of the application (if present), and in credits for game applications."
- Supplement §7.2(c): the "NVIDIA Marks" are "NVIDIA RTX™, NVIDIA GeForce RTX™ in combination with
  GeForce products, and/or NVIDIA Quadro RTX™ in combination with Quadro products". "You will follow
  NVIDIA's use guidelines and specifications for NVIDIA's Marks as to style, color and typeface ... and
  submit a sample of each proposed use of NVIDIA's Marks at least two (2) weeks prior to the desired
  implementation of such use to obtain NVIDIA's prior written approval".
- Supplement §7.1(a): you "may identify NVIDIA on your websites ... as the supplier of the DLSS SDK ...
  provided that all such references to NVIDIA will be subject to NVIDIA's prior review and written
  approval".
- DLSS-RR Integration Guide §4.2: "Both the development and release DLLs (located in ./lib/_/dev/,
  ./lib/_/rel/) included in the NDA SDK package must not be included or distributed in any public
  release. ... To obtain a distributable DLL, please contact NVIDIA."

Consequences for this project:

- No SDK file in git. The mod jar holds no SDK material apart from the shims, which carry their own
  terms. `nvngx_dlssd.dll` and `nvngx_dlssg.dll` are in no release; players download them from NVIDIA.
- `rr_shim.dll` is the SDK "as incorporated in object code format into a software application" (§1c):
  the mod and the shim do far more than the SDK alone (§2a), and the shim is never offered on its own
  (§4b). No SDK source is copied, so the §2b notice is not needed.
- §2c and §4e: the Apache License covers none of the NVIDIA material. `rr_shim.dll` is shipped only under
  `licenses/rr_shim-binary-terms.txt`, which carries NVIDIA's grant limits and restrictions (§4a, §4b, §4d,
  §4e, §4f, §8.1, Supplement §1 and §3, export) and does not make the binary redistributable: users may
  install and use it, not pass it on. The release being free of charge is not a licence term that makes
  the SDK "redistributable at no charge".
- §4c and Supplement §7.1(b): the config screen's About tab, `NOTICE`, the README and the start-up log
  line say "DLSS and Ray Reconstruction by NVIDIA. Uses the NVIDIA DLSS / NGX SDK.", name NVIDIA's marks as
  text (the SDK ships no logo files), and say the mod is not sponsored or endorsed by NVIDIA. The mod has
  no splash screen and is not a game with credits.
- Supplement §4: the release is free and non-commercial; NVIDIA is notified before any commercial release.

## Kim's vsdlssnr (PolyForm Noncommercial 1.0.0; Kim2091 is the licensor)

The frame generation half of the shim follows how Kim's `vsdlssg` (PolyForm Noncommercial 1.0.0, Kim2091
is the licensor) drives DLSS-G through NGX: one evaluate per generated frame, motion normalised by the
motion size, `BackbufferFrameID` and the `OutputDisableInterpolation` buffer. No vsdlssg file is copied;
vsdlssg is D3D12, and the shim's Vulkan code is new.

The shim follows the NGX Vulkan host pattern of `vsdlssnr` (`src/vulkan_ngx.cpp`): the SDK is resolved
through `NGX_SDK_DIR`, linked as `nvsdk_ngx_d.lib` with the dynamic CRT, and `GetNGXResultAsString` is
narrowed to UTF-8 for error text. No file is copied; the shim is written for DLSS-RR and uses the SDK's
public `NGX_VULKAN_*_DLSSD_*` helpers. vsdlssnr's caller-check hook (`src/caller_hook.cpp`) is not ported
and nothing like it exists here.

## Iris GPU Profiler (Kim2091's own mod, nested)

Since 0.10.0 the jar nests `iris-gpu-profiler-0.4.4.jar` (mod id `iris_gpu_profiler`, author Kim2091, the
author of PhaseRR) in `META-INF/jars/` through Fabric's jar-in-jar, so bug reports can include its GPU
timings without a separate install. The jar is included unmodified, under its author's terms; its
`fabric.mod.json` declares no licence. When the player installs the profiler separately too, Fabric Loader
picks one copy (the newer version). It is not compiled against and PhaseRR's code does not call it.

## Minecraft, Fabric Loader, LWJGL

- LWJGL 3.4.3 (BSD-3-Clause) is used from the game's classpath (`lwjgl`, `lwjgl-opengl`,
  `lwjgl-vulkan`, `lwjgl-sdl`). It is not bundled in the jar.
- Fabric Loader and Fabric Loom (Apache-2.0) are build/runtime dependencies, not bundled.
- Minecraft is used only through mixins and its public classes; no game code is copied.

## Mod Menu (MIT) and Cloth Config (LGPL-3.0)

Compile-only, optional dependencies for the config screen. Resolved from local jars at build time and
not bundled; the game loads them from its own `mods` folder.

## Iris Shaders (LGPL-3.0-only)

The mod compiles against the installed Iris jar (compile-only, not bundled) and mixes into
`CompositeRenderer`, `CompositeRenderer$Pass`, `IrisRenderingPipeline`, `ShaderStorageBufferHolder` and
`ShaderStorageBuffer` (one `@WrapOperation`, field accessors), and for entity motion into
`IrisVertexFormats` (a `@WrapOperation` in its static initializer that appends one element to the
ENTITY format), `IrisRenderingPipeline.finalizeLevelRendering` (an `@Inject` after its
`renderFinalPass` call, for the full-window depth; the call order was read with `javap -c`) and `vertices.sodium.ModelToEntityVertexSerializer` (an `@Inject` at the end of
`serialize`) at runtime. For the voxel handshake (Iris 1.12) it reads `IrisRenderingPipeline.customImages`
(field accessor), injects at the head of `IrisRenderingPipeline.beginLevelRendering`, and calls Iris's
public `getStorageBuffers()`, `CustomImage.getName()`/`image()`, `WorldRenderingSettings.getBlockStateIds()`,
`CameraUniforms`, `SystemTimeUniforms`, `ShadowRenderingState`, `VulkanCommandBridge` and the render
backend's `sync`; the order of `beginLevelRendering` (the shadow computes before the begin passes) and
of `ShadowRenderer.renderShadows`, and how Iris keeps Sodium's shadow render lists
(`MixinRenderSectionManagerShadow`: rebuilt every shadow pass), were read from the 1.12.3 jar with a
decompiler for interoperation. Field and method names, and how Iris binds vertex attributes and carries
`entityId` from submit to vertex time, were read from the 1.11.7 jar with `javap` for interoperation.
The entity motion mixins are the mod's own code, modelled on that design; no Iris code is copied. The
licence is declared as `LGPL-3.0-only` in Iris's `fabric.mod.json` (the jar ships no licence file).

Clauses that matter, quoted from the GNU LGPL version 3 (29 June 2007):

- §0: "An “Application” is any work that makes use of an interface provided by the Library, but which
  is not otherwise based on the Library. Defining a subclass of a class defined by the Library is deemed
  a mode of using an interface provided by the Library."
- §4: "You may convey a Combined Work under terms of your choice that, taken together, effectively do
  not restrict modification of the portions of the Library contained in the Combined Work and reverse
  engineering for debugging such modifications, if you also do each of the following: a) Give prominent
  notice with each copy of the Combined Work that the Library is used in it and that the Library and its
  use are covered by this License. ..."

For the Vulkan backend the mod also compiles, in its own source set (`src/irisvk`), against the Iris 1.12
build (since 0.10.0 the public `iris-fabric-1.12.3+mc26.3` from Modrinth, before that the
`iris-fabric-1.12.0-snapshot+mc26.3` build of branch `26.3-new`; both `LGPL-3.0-only`), not bundled. It
mixes into `CompositeRenderer.renderAll` (a `@WrapOperation` on its first `Iterator.next`, the loop over
the passes, read from the 1.12 jar with `javap -c`) and calls Iris's public `VulkanCommandBridge`
(`getDevice`, `encoder`, `commandBuffer`), `Iris.getRenderBackend().sync(...)`, `resetBindings()`,
`VulkanRenderBackend.textures.flush()`, `GraphicsBackend.isVulkan()`,
`IrisRenderingPipeline.getStorageBuffers()`, `ShaderStorageBuffer.buffer()`/`getSize()`,
`RenderTarget.getTextureView(...)` and the uniforms classes named above. The 1.12 source was read
(read-only clone, not built or run) to learn its synchronisation (`VulkanSynchronization`,
`VulkanTextureState`) and image layouts for interoperation; no Iris code is copied. A mixin config plugin
(`boot/MixinGate`) decides from the presence of `net/irisshaders/iris/vulkan/VulkanCommandBridge.class` in
the Iris jar which of the two mixin sets applies.

The mod is an Application in this sense; Iris is not bundled, and this notice names it. If Iris source
is ever copied into this repo, that file carries the LGPL-3.0 notice and this section says which.

## Minecraft's Vulkan backend

Used only through mixins and its public classes, no game code copied: `VulkanInstance.<init>` (a
`@WrapOperation` on the `Set.size()` call just before the extension name list is built) and
`VulkanBackend.createDevice` (a `@ModifyExpressionValue` on the enabled `FeatureSet`, the same point Iris
uses) to add NGX's extensions, and an accessor for `VulkanCommandEncoder.currentRenderPass`. Call order and
locals were read from the 26.3 jar with `javap -c -l`.

## Sodium (Polyform-Shield-1.0.0)

Compile-only for the Iris 1.12 half (the Sodium jar Iris 1.12 runs with), not bundled. For the voxel
handshake the mod mixes into `RenderSectionManager.updateSectionInfo` (an `@Inject` at its head, to learn
which chunk sections changed) and `ChunkRenderList.add` (a `@Redirect` of its section-flags read, which
clears the geometry flag of sections whose terrain the shadow pass skips), and reads `RenderSection`,
`RenderRegion` and `BuiltSectionInfo` through their public members; those classes were read from the
0.9.4 jar with a decompiler for interoperation. The class and method names of Sodium 0.9.2's entity cuboid
path (`mixin.features.render.entity.CubeMixin` and `ModelPartMixin`, `BufferBuilderMixin.push`,
`render.immediate.model.EntityRenderer`) were read with `javap` only to learn which vertex writes the
mod has to cover; the mod hooks Minecraft's `ModelPart.compile` and Iris's serializer, not Sodium. No
Sodium code is copied. Licence: `Polyform-Shield-1.0.0` (`fabric.mod.json`, `LICENSE.md` in the jar).

Clauses that matter, quoted from the PolyForm Shield License 1.0.0:

- Changes and New Works License: "The licensor grants you an additional copyright license to make
  changes and new works based on the software for any permitted purpose."
- Noncompete: "Any purpose is a permitted purpose, except for providing any product that competes with
  the software or any product the licensor or any of its affiliates provides using the software."
- Notices: "You must ensure that anyone who gets a copy of any part of the software from you also gets a
  copy of these terms or the URL for them above ..."

The mod distributes no part of Sodium and does not compete with it.

## ptpack (Kim2091's own shaderpack, LicenseRef-Proprietary)

The voxel handshake (`irisvk/ModVoxels.java`) follows the interface in ptpack's
`docs/design/MOD-VOXELS.md` and repeats the pack's box formulas (the volume's box, `cascadeLoCell`) and
block id bits, so the mod picks the sections the pack's shadow pass must redraw. Both projects belong to
the same author; the formulas are shared on purpose. No shaderpack code is used.

## Physics Mod Pro (all rights reserved)

Installed next to the mod in the test instance. Licence: "All rights reserved" (`fabric.mod.json`) and
`LICENSE_physicsmod` ("All Rights Reserved"). Only its class names were listed (`unzip -l`) to know which
renderers it mixes into, and for the full-window depth the annotations and constant pool of
`mixins.smoke.MixinFinalPassRenderer` and the mixin config's entries were read with `javap -v` to learn
that it injects at the return of `finalizeLevelRendering` and samples the main depth texture. It was not
decompiled, and nothing of it is used or copied; the mod only orders its own hook before that one.

## MixinExtras (MIT)

`@WrapOperation` comes from MixinExtras, which Fabric Loader ships; it is not bundled.

## Shaderpack side

The DLSS-RR guide pass lives in Phase Shaders, not in this repo. Its specular albedo is
Schlick's Fresnel approximation with a roughness-lowered grazing term, written for the pack; the RR
integration guide's `EnvBRDFApprox2` appendix code was not copied.

## Vulkan-Headers (Apache-2.0)

The shim uses `vulkan/vulkan.h` from the installed Vulkan SDK (`VULKAN_INCLUDE_DIR`), headers only.
`vulkan-1.dll` is the system loader installed with the GPU driver; it is not linked by the shim.

## Gradle wrapper (Apache-2.0)

`gradlew`, `gradlew.bat` and `gradle/wrapper/gradle-wrapper.jar` are generated by Gradle 9.3.1 and are
Gradle's own files.
