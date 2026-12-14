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

## Next: ray traced shadows (stage 3)

The plan for the first visible effect:

1. Find where the level pass ends in the renderpearl frame (main colour + depth targets as
   `VulkanGpuTexture`) and get their `VkImage` / `VkImageView` handles.
2. After the opaque level geometry, run a compute pass: reconstruct the world position of each pixel
   from depth and the inverse view-projection matrix, trace one ray towards the sun against the TLAS,
   and darken the colour where it is occluded.
3. Keep the TLAS alive for the frame (double-buffer it, since the tick rebuild and frame rendering
   run at different rates).
4. Add an option to turn the effect off and to trace at half resolution.
