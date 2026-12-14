# RTCraft

**English** · [Polski](README.pl.md) · [Architecture](docs/architecture.md)

Experimental **hardware ray tracing** for Minecraft: Java Edition 26.4 (Fabric).

Minecraft 26.4 ships a new Vulkan backend (`com.mojang.renderpearl`). RTCraft hooks into it,
enables the Vulkan ray query extensions on the game's own `VkDevice` and uses the GPU's RT cores
(`VK_KHR_acceleration_structure` + `VK_KHR_ray_query`) inside the game.

Client-side only. Works on servers like any other rendering mod.

> **Status:** early development. The ray tracing pipeline runs and is verified on an RTX 5070,
> but nothing is drawn on screen yet. See the roadmap below.

## How it works

1. **Device setup.** Minecraft keeps a list of optional Vulkan "feature sets" it enables when the GPU
   supports them. A mixin adds a ray query feature set (`VK_KHR_acceleration_structure`,
   `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`, `bufferDeviceAddress`). GPUs without RT
   support simply skip it and the game runs unchanged.
2. **Self-test.** Right after the device is created, a one-triangle BLAS/TLAS is built and a compute
   shader traces two rays against it. RT stays off unless both rays return the expected result.
3. **World acceleration structure.** Every 16×16×16 section around the player is meshed from block
   occupancy (exposed faces only, including culling against neighbouring sections) and built into its
   own BLAS. A TLAS is rebuilt every client tick, relative to the player's section so it keeps full
   float precision far from the world origin. Block changes rebuild only the affected sections.
   Geometry comes from the world itself, not from the renderer, so it works the same with vanilla
   rendering and with Sodium.
4. **Probe.** A debug compute shader traces a ray straight down from the player's eye every 5 seconds
   and compares the GPU hit distance with a CPU reference (logged as `MATCH` / `MISMATCH`).

GPU memory is managed with RTCraft's own VMA allocator (buffer device address enabled), separate from
the game's. All GPU work happens on the client thread with at most one batch in flight, so the game
is never blocked waiting for RT work.

## Roadmap

| Stage | Goal | Status |
|---|---|---|
| 0 | Reverse-engineer the `renderpearl` Vulkan backend (device creation, queues, buffers, render passes) | done |
| 1 | Enable ray query extensions on the game's device + RT self-test | done (154 ms, RTX 5070) |
| 2 | Per-section BLAS from world blocks + TLAS every tick | done (2028 sections, 1.6 M triangles, 102 MB, probe 4/4 match) |
| 3 | Ray traced sun shadows: full-screen pass that reconstructs world positions from depth and traces towards the sun | planned |
| 4 | RT ambient occlusion + water reflections | planned |
| 5 | One-bounce GI, temporal accumulation + denoising, reduced-resolution tracing | planned |
| 6 | Iris integration: expose the TLAS / RT results to shader packs (extend Iris or LGPL fork) | planned |

Known limitations of the current geometry:

- Only full occluding blocks are included. Leaves, fences, slabs, stairs and other partial blocks
  do not cast RT shadows yet.
- Section meshing runs on the client thread with a 3 ms per-tick budget; it should move to a worker.
- RT radius is 8 chunks (`-Drtcraft.radius=<chunks>`).

## Requirements

- Minecraft: Java Edition **26.4** with the Vulkan backend
- Fabric Loader ≥ 0.20.1, Fabric API
- A GPU and driver with Vulkan ray query support (NVIDIA RTX 20 series or newer, AMD RX 6000 or newer,
  Intel Arc)

## Options

| JVM flag | Effect |
|---|---|
| `-Drtcraft.disable=true` | Never enable ray tracing |
| `-Drtcraft.radius=8` | RT radius around the player, in chunks |

## Building

Requires JDK 25.

```sh
./gradlew build          # jar in build/libs/
./gradlew runRtTest      # dev client that joins run/saves/rt-test directly
```

Watch the log for `RTCraft` lines: the self-test result and the periodic `RT world:` stats with the
probe result.

## Shader packs and Iris

Iris is LGPL-3.0, so RTCraft can extend it or ship a fork with its sources. Shader packs are not
bundled: their licenses generally forbid redistribution (for example SEUS), so they stay in the
user's `shaderpacks/` folder.

## License

LGPL-3.0-or-later. See `COPYING` and `COPYING.LESSER`.
