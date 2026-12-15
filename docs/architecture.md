# RTCraft architecture

**English** · [Polski](architecture.pl.md)

## Source layout

All code is client-side, in `src/client/java/dev/rtcraft/client/`.

| File | Role |
|---|---|
| `RTCraftClient.java` | Entrypoint. Registers chunk load/unload and end-of-tick events. |
| `mixin/VulkanFeatureSetsMixin.java` | Adds the ray query feature set to `VulkanFeatureSets.optionalFeatureSets()`. |
| `mixin/VulkanDeviceMixin.java` | Runs after `VulkanDevice` is constructed; hands the device to `RtContext`. |
| `mixin/ClientLevelMixin.java` | `ClientLevel.sendBlockUpdated` → marks RT sections dirty. |
| `rt/RtFeatureSets.java` | The extensions and features required for ray queries. |
| `rt/RtContext.java` | Global RT state: availability flag, `WorldAccel` instance, `fail()` kill switch. |
| `rt/RtSelfTest.java` | One-triangle BLAS/TLAS + compute ray query, run once at device creation. |
| `rt/WorldAccel.java` | World acceleration structure: section BLAS management and per-tick TLAS. |
| `rt/SectionMesher.java` | Padded 18³ occupancy grid → exposed cube faces, plus the partial blocks (section-local coordinates). |
| `rt/BlockGeometry.java` | What a block looks like to the rays, from its baked model; light and glass colours of modded blocks. |
| `rt/OtherShaders.java` | Pauses all RTCraft graphics while an Iris shader pack is in use. |
| `rt/EntityAccel.java` | Mobs, players and items for the rays: per-frame BLAS + TLAS, texture atlas. |
| `mixin/SpriteContentsAccessor.java` | Reads the pixels of block textures (cut-out holes, colours). |
| `rt/RtProbe.java` | Debug compute pass that traces one ray and reads back the hit distance. |
| `rt/GpuAlloc.java` | VMA allocator with buffer device address; `DEVICE` / `UPLOAD` / `READBACK` buffers. |
| `rt/VkMem.java` | Raw Vulkan buffer helper (used by the self-test) and `check()` for `VkResult`. |
| `rt/ShaderCompiler.java` | GLSL → SPIR-V 1.4 with the shaderc library bundled with Minecraft. |
| `rt/RtShadows.java` | Ray traced sun/moon shadow pass on the main render target. |
| `mixin/LevelRendererMixin.java` | Copies colour and depth before translucent terrain; runs the RT passes after the level frame graph. |
| `mixin/GameRendererMixin.java` | Captures the level projection matrix. |
| `DevCapture.java` | `runRtCapture` helper: before/after and debug screenshots. |
| `rt/RtConfig.java` | Player switches (RT graphics, RT water), saved to `config/rtcraft.properties`. |
| `mixin/VideoSettingsScreenMixin.java` | Adds the RTCraft section to Video Settings. |

## Hooking into the renderpearl backend

`com.mojang.renderpearl.backend.vulkan.VulkanBackend` picks a physical device and creates the
`VkDevice` from a composite `FeatureSet`: the required sets plus every optional set the device
supports. `FeatureSet` holds extension names and `VulkanFeature`s (a features struct + boolean field),
and the backend chains the feature structs into `VkDeviceCreateInfo.pNext` itself. Adding one more
optional set is therefore enough to enable ray queries; no device creation code is replaced.

`VulkanDevice` exposes `vkDevice()`, `graphicsQueue()` (`VulkanQueue` record: `VkQueue` + family
index), `computeQueue()`, `transferQueue()` and `vma()`. LWJGL loads the KHR function pointers from
the `VkDeviceCreateInfo`, so `vkDevice.getCapabilities()` reflects the extensions we added.

## Threading and synchronisation

- Everything runs on the client thread (the render thread in Minecraft). Chunk events, block updates
  and the end-of-tick handler all arrive there, so `WorldAccel` needs no locks.
- RTCraft records its own command buffer and submits it to the game's graphics queue between the
  game's own submissions, on the same thread, so the queue is never used concurrently.
- One fence guards the single batch in flight. If the GPU has not finished the previous batch,
  the tick is skipped; the client never waits on the GPU.
- Old BLAS objects are destroyed only when no batch is in flight, so nothing on the GPU can still
  reference them.

## World acceleration structure

1. **Dirty tracking.** Chunk load marks every non-empty section of the chunk and its 4 neighbouring
   columns (border faces may change). Chunk unload queues removal. Block updates mark the section
   and the neighbour across any face the block touches. When the client switches levels, all state
   is reset and the loaded chunks around the player are scanned again.
2. **Snapshot.** For a dirty section within the RT radius, occupancy by full opaque cubes and leaves
   (`BlockGeometry.kind` = `CUBE`) is copied into an 18³ grid: the section plus a one-voxel border from the 6 face neighbours.
   Unloaded neighbours count as solid (no faces), the space above the world counts as air.
3. **Meshing.** Every solid voxel emits a quad for each face whose neighbour is empty. Fully buried
   sections produce no triangles and get no BLAS. Blocks of kind `PART` (slabs, stairs, fences, walls, doors,
   bars, modded furniture and machines) add the quads of their baked model, picked with the chunk renderer's
   seed so random variants match. Cut-out textures are read at 16 texels per block and only their opaque
   rectangles are emitted. Blocks drawn by a block entity renderer add the boxes of their outline shape.
   Nothing is listed by name, so blocks from other mods work the same way. A resource reload rebuilds all
   sections, because models may have changed.
4. **BLAS build.** Vertices and indices go to upload buffers, sizes are queried, storage is allocated,
   and all builds of the tick are recorded into one command buffer with one shared scratch buffer.
   The tick budget is 3 ms of meshing or 64 sections, nearest first.
5. **TLAS build.** Every tick in which something changed, one instance per section is written with a
   translation of `section origin − TLAS origin`, where the TLAS origin is the player's section corner.
   Keeping coordinates small preserves float precision.
6. **Eviction.** Every 2 seconds, sections farther than radius + 2 chunks are freed and marked dirty
   again in case the player returns.

## Debugging

- `RT self-test PASSED/FAILED` appears once at startup.
- `RT world: N sections, T triangles, M MB GPU, D dirty | probe down: GPU t=… CPU t=… -> MATCH`
  appears every 5 seconds in a world.
- Any exception in the RT code path calls `RtContext.fail()`, which logs it and turns RT off for the
  session; the game keeps running.
- `./gradlew runRtTest` joins `run/saves/rt-test` directly. Put any world there to test with it.

## Ray traced shadows (stage 3)

`LevelRendererMixin` runs `RtShadows.render()` right after `LevelRenderer.render` executes its frame graph,
so the main target holds the finished level (sky, terrain, entities, translucents) but not yet the hand or
the GUI. `GameRendererMixin` captures the exact level projection, including view bobbing.

1. **Inputs.** The main target's colour (RGBA8) and depth (D32, reversed Z: 0 is far) are `VulkanGpuTexture`s
   that renderpearl keeps in `VK_IMAGE_LAYOUT_GENERAL`. They are created with sampled + copy usage but not
   storage, so the pass reads them through samplers and writes into its own storage image.
2. **Command stream.** The pass records a transient command buffer from the game's `VulkanCommandEncoder`
   and hands it over with `execute()`, so it runs in order inside the game's own frame submission. Global
   memory barriers before and after keep it ordered with the game's work and with the tick's TLAS build.
3. **Shader.** For each pixel: world position from depth and the inverse view-projection, normal from the
   neighbouring depths (snapped to the block axes when close), then `shadowRays` rays inside a cone around
   the light direction (sun, or moon at night, as in `SkyRenderer`). Back faces trace too, so solid blocks
   shadow their own far side while grass, which is not in the TLAS, stays lit.
   Mobs take the normal of their model from a short ray into the entity TLAS.
4. **Sky exposure.** `WorldAccel` keeps a heightmap of the highest roof block per column (leaves ignored).
   Pixels more than a few blocks below it get no sun shadow: vanilla sky light already darkens them and
   torch light must not be shadowed by the sun.
5. **Output.** Shadowed colour is multiplied by a cool tint, lit colour by a slight warm tint, then the
   storage image is copied back into the main colour target.
6. **Lifetime.** Descriptor sets, replaced images, removed BLASes and old TLAS buffers are destroyed through
   the encoder's `queueForDestroy`, i.e. only after every frame that could still use them has finished.

## Ray traced water

The resolve pass works with the depth of the surface behind the water (see *Looking through glass and water*), so on
water pixels it knows the bottom. The heightmap buffer has a
second plane with the water surface height per column. If the depth point lies below that surface, the view
ray is intersected with the surface plane. At that point the resolve pass builds a normal from six moving
waves (calmer with distance), traces a reflection ray through the TLAS (up to 160 blocks), and takes the
colour of the hit from the screen when it is visible, else from a dim fallback that fades into the sky
colour. The reflection is mixed in with Schlick Fresnel, and a sun glint is added where the surface is not
in shadow. The effect fades out at the edge of the traced area.

## Looking through glass and water

Translucent terrain (stained glass, water seen from below) writes depth. Lighting the pane instead of the view behind
it put the pane's own shadow, AO and noise over everything seen through it, so the order is:

1. `LevelRendererMixin` splits the level's render pass just before translucent terrain, and `RtShadows` copies the
   opaque colour and depth. The copy is skipped when the RT passes are off.
2. The SURFACE compute pass runs first and picks the surface to light for each pixel: the opaque one behind the glass or
   water, or the front one where the layer is nearly opaque. It writes `surfDepth`, `surfColor` and `motionDepth`.
3. TRACE, the blurs and RESOLVE light that surface. `addLayer` in RESOLVE then lays the glass back over the result: the
   layer's alpha is estimated from the colours with and without it (`layerAlpha`).
4. DLSS motion vectors use `motionDepth`, so the view behind clear glass moves correctly. While DLSS is on, the ray
   noise also changes every frame; a fixed pattern would be rebuilt by DLSS as dots.
5. `glassReflect` finds the nearest pane along the view ray in the glass BLASes (clear glass included, coloured white),
   then traces the mirrored ray. Its result is mixed in by angle: faint from straight on, strong at low angles.

The heightmap keeps two water surfaces per column, so the sea under a raised pool is still shaded as water. Past the
traced area `farWater` continues the water level found at its edge.

`blockReflect` colours what a mirrored ray hits: from the screen where that spot and side are visible (with its RT
shadow), else from the block atlas. Each face of the opaque meshes has three words for it (`WorldAccel.faceMaterials`):
material and direction, place in the atlas, tint and light level. The hit is lit by the sky, the sun with a shadow ray,
and the block lights.

Ice has its own bit in the glass words: `glassReflect` gives it a stronger, slightly uneven mirror and takes most of the
blue out.

## Mobs and players

1. `LevelRendererMixin` calls `captureEntities` before the game submits its own features. `EntityAccel` extracts and
   submits every entity within 48 blocks (64 at most, also the local player and those off screen) into a
   `SubmitNodeCollector` that keeps the quads of models, armour and items. This works for modded entities; a renderer that
   throws is left out and logged once.
2. Quads with their texture corners, tint, light and normal go into a buffer. They are built into one BLAS in a TLAS of
   its own every frame, so the world's TLAS still needs only one rebuild per tick.
3. Entity textures are copied on the GPU into a 2048² atlas image, used for cut-out holes and for colours in reflections.
   `TextureResourcesMixin` adds the copy usage to textures loaded from images.
4. `entBlocked` is tested by the sun, AO, block light and hand light rays. The held light ignores the local player.
   `entReflect` puts entities into the reflections of water, glass and ice: the screen colour where the spot is visible,
   else its texture under the light there.
5. In first person the player's own body carries a flag: it casts a sun shadow and is reflected, but the ground under it
   gets no occlusion from it, since nobody sees that body.
6. `SubmitNodeCollectionMixin` removes the game's round shadow under mobs while these shadows are on.

## Look (stage 4)

- **AO:** the trace pass also shoots short cosine-distributed rays (2.5 blocks) from block faces; the result is
  blurred with the shadows and darkens corners and overhangs.
- **Glassy water:** the bottom is gathered from a small disc around the wave-shifted point (removes the stripes
  of the vanilla water texture), part of the vanilla blue layer is undone, then depth-based absorption,
  Fresnel reflections and sun glint are applied.
- **Custom sky:** sky pixels are replaced by a procedural sky (gradient with sunrise/sunset colours, round sun
  and moon, twinkling stars, fbm clouds on a plane at Y 270). Vanilla clouds are switched off through
  `LevelRenderer.shouldRenderClouds`, and far terrain is blended into the new horizon.
- **Block lights:** emissive blocks (torches, lanterns, glowstone, lava...) are collected while sections are
  meshed. `WorldAccel` keeps a grid of 8x8x8-block cells around the origin, each listing up to 8 lights that
  reach it. Where sunlight does not reach, the resolve pass traces shadow rays to up to 4 of those lights and
  darkens occluded light and tints visible light by the source colour (soul fire blue, redstone red...).
- **Cinematic look:** quarter-resolution bloom (bright pass, separable Gaussian), a warm glow around the sun on
  distant terrain, and a final grade (saturation, gentle S-curve).

## Render scale

`GameRendererMixin` swaps `GameRenderer.mainRenderTarget` for a smaller `MainTarget` around `renderLevel()`.
Everything the level frame graph creates is sized from that target, so terrain, entities, translucency, the
RT passes and the hand all run at the lower resolution. Afterwards `RtUpscale` scales the colour into the real
main target (Catmull-Rom bicubic with 9 bilinear taps, then contrast-adaptive sharpening) and the GUI is drawn
at full resolution. With post effects active (spectating a mob) the level is rendered natively. 

## DLSS

NVIDIA DLSS Super Resolution replaces the built-in upscaler when the player picks a DLSS mode:

- **Native bridge:** `native/dlss/rtcraft_dlss.cpp` is a small C ABI over the NGX Vulkan API, linked statically
  with `nvsdk_ngx_s.lib`. Java calls it with the FFM API (`Dlss.java`); no JNI. `native/dlss/build.cmd` (or
  `gradlew buildDlss`) needs MSVC, the Windows SDK, Vulkan-Headers and the DLSS SDK, which stays outside the
  repository (its licence does not allow publishing it in source form). The two DLLs land in `build/native` and
  are bundled into the jar under `natives/windows-x64`, then extracted to `.minecraft/rtcraft/natives` at runtime.
  A jar built without them simply has no DLSS option.
- **Device extensions:** NGX lists the extensions it needs; they are added as an optional FeatureSet, so the
  game enables them only when the GPU supports them. NGX is initialised right after the device is created and
  shut down before it is destroyed.
- **Per frame:** the render size comes from NGX's optimal settings for the mode. The level projection gets a
  Halton (2, 3) sub-pixel jitter. After the level is drawn, a compute pass writes camera motion vectors from the
  low-resolution depth (reprojecting with the unjittered matrices of this and the previous frame; the hand is
  treated as static). DLSS then runs with colour, reversed-Z depth and motion vectors, writes the full-resolution
  image, and that image is copied into the main target before the GUI is drawn. History is reset on teleports
  and size changes. Any NGX error turns DLSS off for the session and falls back to the built-in upscaler.

## Built-in packs

`RtPacks` registers resource packs that live in the jar (`src/client/resources/resourcepacks`) with Fabric's
`ResourceLoader.registerBuiltinPack`. Enabled by default:

- `smooth_font`, `smooth_font_round`, `smooth_font_lato` each replace `minecraft:font/default` with a TrueType
  provider (Fira Sans Medium, Varela Round, Lato Bold; oversampled) in front of the vanilla bitmap fonts, which stay
  as a fallback for missing characters. The Text Font option keeps exactly one of them selected (or none).
- `clear_water` replaces the water textures with a flat light grey at alpha 0.35. That removes the stripe pattern
  everywhere, and the RT water shader subtracts exactly this known layer (tinted by the default water colour)
  before applying its own absorption, reflection and glint. The RT Water switch turns this pack on and off with it.
- `clear_glass` replaces the glass textures (plain, stained, tinted) with a flat tint and a thin edge. The white
  streaks of the vanilla texture are single pixels that read as dots over the view.

## Under water

When the camera is in water (`CameraRenderState.fogType`), Java finds the surface above it and passes it with a
night vision flag (night vision, or conduit power under water). RESOLVE then darkens each pixel with its depth
below the surface, fades the view into a green-teal haze, and marches 16 steps along the view ray (start offset by interleaved gradient noise, an even dither instead of white
noise specks); each step casts
a ray query towards the sun up to the surface, and lit steps add light modulated by a moving noise at the point
where the sun ray leaves the water, which gives drifting light shafts. `WaterFogEnvironmentMixin` pushes vanilla's
thick blue water fog far away while RT water is on, and `WaterFluidMixin` skips vanilla's tiny dark `underwater`
particles, which that fog used to hide.

## Global illumination

TRACE shoots 2 cosine-distributed rays (24 blocks) from every block face. At a hit, the face normal comes from the
mesh's per-face data word (axis and flags, written by the mesher), a shadow ray checks whether the sun reaches that face, and its colour is read from the screen when the hit
point is visible there (projected with the inverse of `invViewProj` and checked against the depth buffer), or a
neutral albedo otherwise. The bounce goes into `aoImg.gba`. RESOLVE filters it with the same edge-aware weights as
AO plus a second, wider ring of taps (stride 3), and adds `colour × GI`, strongest where the pixel gets no direct sun.
Off switch: `RtConfig.gi`; strength: `-Drtcraft.giStrength` or a shader pack's `giStrength`. Debug view 6.

## RTCraft shader packs

`RtShaderPack` registers a client reload listener. On every resource reload it reads `assets/rtcraft/shaderpack/`
from the active resource packs (top-most file wins): `settings.properties` and the hook files `common.glsl`,
`grade.glsl`, `sky.glsl`, `surface.glsl`, `water.glsl`. When the result differs, a generation counter goes up;
`RtShadows.render` notices, recompiles all eight passes (about 150–600 ms, once), waits for the GPU and swaps the
pipelines. Each pass's source has a marker at the end of COMMON, replaced by:

1. the pack's `#define`s (`saturation` → `RT_SATURATION`, `r, g, b` → `vec3`) and `RT_HAS_<HOOK>` for each hook file;
2. `PACK_DEFAULTS`: built-in values inside `#ifndef`;
3. the pack's GLSL files;
4. `PACK_DEFAULT_HOOKS`: built-in hook functions inside `#ifndef RT_HAS_<HOOK>`.

If a pack does not compile, `RtShaderPack.reject` logs the error, shows it in chat and the built-in look is
compiled instead. A few settings (`bloom`, `aoStrength`, `giStrength`) are read in Java and go through the push
constants. The format for pack authors is in [shaderpacks.md](shaderpacks.md); `resourcepacks/shader_warm_film`
is a built-in sample.

## JIT workaround

JDK 25's C2 compiler crashes when it recompiles `GameRenderer.renderLevel` with our hooks inlined (seen at
shutdown with DLSS on). `JitWorkaround` adds a compiler directive at start-up that keeps only that method out of
C2; set `-Drtcraft.noJitWorkaround=true` to skip it.

## Settings

`RtConfig` holds the player switches (`enabled`, `water`, `cinematic`, `sky`, `gi`, `renderScale`, `dlss`) and
saves them to `config/rtcraft.properties`. `mixin/VideoSettingsScreenMixin.java` adds an "RTCraft" section with
them at the bottom of the Video Settings screen.

## Next

- Temporal accumulation (reprojected history) for GI, AO and the light shafts: fewer rays for the same smoothness.
- Section meshing on a worker thread; PBR maps on partial blocks.