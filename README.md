# RTCraft

**English** · [Polski](README.pl.md) · [Architecture](docs/architecture.md)

Experimental **hardware ray tracing** for Minecraft: Java Edition 26.4 (Fabric).

Minecraft 26.4 ships a new Vulkan backend (`com.mojang.renderpearl`). RTCraft hooks into it,
enables the Vulkan ray query extensions on the game's own `VkDevice` and uses the GPU's RT cores
(`VK_KHR_acceleration_structure` + `VK_KHR_ray_query`) inside the game.

Client-side only. Works on servers like any other rendering mod.

> **Status:** early development. Ray traced sun and moon shadows are visible in game (verified on an
> RTX 5070). See the roadmap below.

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
4. **Shadows.** Right after the level is drawn, a compute pass reconstructs each pixel's world position
   from the depth buffer, estimates its normal and traces a few rays inside the sun's disc against the TLAS.
   Shadowed surfaces get darker and cooler, lit ones slightly warmer. Pixels under a roof (caves, houses)
   are left to vanilla lighting, so torch-lit areas are never darkened by the sun. At night the moon casts
   faint shadows. With an Iris shader pack active, the pass is skipped.
5. **Probe.** A debug compute shader traces a ray straight down from the player's eye every 5 seconds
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
| 3 | Ray traced sun and moon shadows with soft penumbrae, leaves included, caves left to vanilla light | done |
| 4 | Ray traced water (waves, reflections, Fresnel, sun glint) + RT ambient occlusion | water done, AO planned |
| 5 | One-bounce GI, temporal accumulation + denoising, reduced-resolution tracing | planned |
| 6 | Iris integration: expose the TLAS / RT results to shader packs (extend Iris or LGPL fork) | planned |

Known limitations of the current geometry:

- Full opaque blocks and leaves are included. Fences, slabs, stairs, glass and other partial blocks
  do not cast RT shadows yet; entities receive shadows but do not cast them.
- Section meshing runs on the client thread with a 3 ms per-tick budget; it should move to a worker.
- RT radius is 8 chunks (`-Drtcraft.radius=<chunks>`).

## Requirements

- Minecraft: Java Edition **26.4** with the Vulkan backend
- Fabric Loader ≥ 0.20.1, Fabric API
- A GPU and driver with Vulkan ray query support (NVIDIA RTX 20 series or newer, AMD RX 6000 or newer,
  Intel Arc)

## Options

In game: **Options → Video Settings → RTCraft (ray tracing)** has four switches: **RT Graphics** (everything
RTCraft draws), **RT Water**, **Cinematic Look** (bloom, richer colours, warm glow around the sun) and
**Custom Sky** (colourful sky, round sun and moon, stars, soft clouds instead of the blocky ones), plus a
**Render Scale** slider: the world is drawn at a lower resolution and sharpened up to the window size, the
GUI stays sharp. On an RTX 5070 at 1920x1080 with all RT effects: 585 FPS at 100%, 944 FPS at 67%,
1262 FPS at 50%. On NVIDIA RTX cards there is also a **DLSS** button (Off, Quality, Balanced, Performance,
Ultra Perf.): DLSS Super Resolution renders the world at a lower resolution and rebuilds a sharp, anti-aliased
full-resolution image, which looks much better than the plain Render Scale at the same speed class. When DLSS is
on, its mode sets the render size and the slider is ignored. **Text Font** swaps the square pixel font for a
smooth, anti-aliased one: Fira Sans, Varela Round or Lato (all SIL Open Font License 1.1), or Off for the classic
font. With RT Water on, water has depth (it fades to green-teal within a few blocks), mirror-like ray traced
reflections and a bright sun glint; under water the view darkens with depth and the sun shines through the waves
in ray traced light shafts (night vision and conduit power still brighten it as in vanilla). Everything is saved to `config/rtcraft.properties`;
Smooth Text and the clear water texture used by RT Water are built-in resource packs, so they also show up (and
can be switched) in the Resource Packs screen.

Advanced settings are JVM flags:

| JVM flag | Effect |
|---|---|
| `-Drtcraft.disable=true` | Never enable ray tracing |
| `-Drtcraft.radius=8` | RT radius around the player, in chunks |
| `-Drtcraft.noShadows=true` | Turn the shadow pass off |
| `-Drtcraft.shadowRays=4` | Shadow rays per pixel (more = smoother penumbrae) |
| `-Drtcraft.shadowStrength=1.0` | How dark shadows are (0 = off) |
| `-Drtcraft.shadowSoftness=0.035` | Size of the light source (penumbra width) |
| `-Drtcraft.tint=1.0` | Warm/cool colour grading of lit and shadowed areas (0 = none) |
| `-Drtcraft.aoStrength=0.7` | Ray traced ambient occlusion strength (0 = off) |
| `-Drtcraft.aoRays=3` | AO rays per pixel |
| `-Drtcraft.bloom=0.45` | Bloom strength |
| `-Drtcraft.lightShadows=1.0` | Strength of shadows from torches and other light blocks (0 = off) |
| `-Drtcraft.debug=0` | 1 = shadow mask, 2 = normals, 3 = sky exposure, 4 = water detection, 5 = AO |

## Building

Requires JDK 25.

```sh
native\dlss\build.cmd   # optional, Windows: builds the DLSS bridge into build/native (see below)
./gradlew build          # jar in build/libs/
./gradlew runRtTest      # dev client that joins run/saves/rt-test directly
./gradlew runRtCapture   # same, saves before/after and debug screenshots to run/screenshots, then quits
```

Watch the log for `RTCraft` lines: the self-test result and the periodic `RT world:` stats with the
probe result.

## Shader packs and Iris

Iris is LGPL-3.0, so RTCraft can extend it or ship a fork with its sources. Shader packs are not
bundled: their licenses generally forbid redistribution (for example SEUS), so they stay in the
user's `shaderpacks/` folder.

## License

LGPL-3.0-or-later. See `COPYING` and `COPYING.LESSER`.
