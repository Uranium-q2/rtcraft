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
| `rt/SectionMesher.java` | Padded 18³ occupancy grid → exposed cube faces (section-local coordinates). |
| `rt/RtProbe.java` | Debug compute pass that traces one ray and reads back the hit distance. |
| `rt/GpuAlloc.java` | VMA allocator with buffer device address; `DEVICE` / `UPLOAD` / `READBACK` buffers. |
| `rt/VkMem.java` | Raw Vulkan buffer helper (used by the self-test) and `check()` for `VkResult`. |
| `rt/ShaderCompiler.java` | GLSL → SPIR-V 1.4 with the shaderc library bundled with Minecraft. |
| `rt/RtShadows.java` | Ray traced sun/moon shadow pass on the main render target. |
| `mixin/LevelRendererMixin.java` | Runs the shadow pass after the level frame graph. |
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
2. **Snapshot.** For a dirty section within the RT radius, block occupancy (`!isAir && canOcclude`)
   is copied into an 18³ grid: the section plus a one-voxel border from the 6 face neighbours.
   Unloaded neighbours count as solid (no faces), the space above the world counts as air.
3. **Meshing.** Every solid voxel emits a quad for each face whose neighbour is empty. Fully buried
   sections produce no triangles and get no BLAS.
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
   shadow their own far side while grass and entities, which are not in the TLAS, stay lit.
4. **Sky exposure.** `WorldAccel` keeps a heightmap of the highest roof block per column (leaves ignored).
   Pixels more than a few blocks below it get no sun shadow: vanilla sky light already darkens them and
   torch light must not be shadowed by the sun.
5. **Output.** Shadowed colour is multiplied by a cool tint, lit colour by a slight warm tint, then the
   storage image is copied back into the main colour target.
6. **Lifetime.** Descriptor sets, replaced images, removed BLASes and old TLAS buffers are destroyed through
   the encoder's `queueForDestroy`, i.e. only after every frame that could still use them has finished.

## Ray traced water

Water does not write depth, so on water pixels the depth buffer holds the bottom. The heightmap buffer has a
second plane with the water surface height per column. If the depth point lies below that surface, the view
ray is intersected with the surface plane. At that point the resolve pass builds a normal from six moving
waves (calmer with distance), traces a reflection ray through the TLAS (up to 160 blocks), and takes the
colour of the hit from the screen when it is visible, else from a dim fallback that fades into the sky
colour. The reflection is mixed in with Schlick Fresnel, and a sun glint is added where the surface is not
in shadow. The effect fades out at the edge of the traced area.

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
at full resolution. With post effects active (spectating a mob) the level is rendered natively. DLSS Super
Resolution will replace the upscaler at the same spot.

## Settings

`RtConfig` holds the player switches (`enabled`, `water`) and saves them to `config/rtcraft.properties`.
`mixin/VideoSettingsScreenMixin.java` adds an "RTCraft" section with both switches at the bottom of the
Video Settings screen.

## Next: AO (stage 4)

- Short AO rays from the same reconstructed positions, accumulated over frames.