# RTCraft

**English** · [Polski](README.pl.md) · [Architecture](docs/architecture.md)

Experimental **hardware ray tracing** for Minecraft: Java Edition 26.4 (Fabric).

Minecraft 26.4 ships a new Vulkan backend (`com.mojang.renderpearl`). RTCraft hooks into it,
enables the Vulkan ray query extensions on the game's own `VkDevice` and uses the GPU's RT cores
(`VK_KHR_acceleration_structure` + `VK_KHR_ray_query`) inside the game.

Client-side only. Works on servers like any other rendering mod.

> **Status:** early development, but already a full built-in shader: ray traced shadows, ambient
> occlusion, one-bounce global illumination, coloured light from torches, lanterns and other light blocks
> (and from the one in your hand), dark caves, sun rays, mirror-like water, under-water light shafts, stained
> glass that colours the sunlight, a custom sky with moon phases, LabPBR materials from resource packs, wet
> surfaces in rain, bloom and DLSS (verified on an RTX 5070). Mobs, players and blocks added by other mods are ray traced too.
> No shader pack and no Iris needed. See the roadmap below.

## How it works

1. **Device setup.** Minecraft keeps a list of optional Vulkan "feature sets" it enables when the GPU
   supports them. A mixin adds a ray query feature set (`VK_KHR_acceleration_structure`,
   `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`, `bufferDeviceAddress`). GPUs without RT
   support simply skip it and the game runs unchanged.
2. **Self-test.** Right after the device is created, a one-triangle BLAS/TLAS is built and a compute
   shader traces two rays against it. RT stays off unless both rays return the expected result.
3. **World acceleration structure.** Every 16×16×16 section around the player is turned into triangles and
   built into its own BLAS. Full blocks and leaves give their exposed faces; slabs, stairs, fences, doors and
   other partial blocks give the shape of their block model, with the holes in cut-out textures left open. A TLAS is rebuilt every client tick, relative to the player's section so it keeps full
   float precision far from the world origin. Block changes rebuild only the affected sections.
   Geometry comes from the world itself, not from the renderer, so it works the same with vanilla
   rendering and with Sodium.
4. **Shadows.** Right after the level is drawn, a compute pass reconstructs each pixel's world position
   from the depth buffer, estimates its normal and traces a few rays inside the sun's disc against the TLAS.
   Shadowed surfaces get darker and cooler, lit ones slightly warmer. Pixels under a roof (caves, houses)
   are left to vanilla lighting, so torch-lit areas are never darkened by the sun. At night the moon casts
   faint shadows. With an Iris shader pack active, the pass is skipped.
5. **Glass and water.** The picture is copied before see-through blocks are drawn, so light, shadows and GI are
   worked out for what is *behind* a pane or the water surface, and the glass is then laid back over it, with a ray
   traced reflection of the surroundings. Ice reflects nearly as much as water does. What
   is off screen is reflected too, with its own texture, sunlight, shadows and lamp light.
6. **Mobs and players.** Every frame the entities within 48 blocks, your own character included, are turned into
   triangles with their armour and held items. They cast shadows from the sun, the moon and block light, and show up in
   glass, ice and water even when they are off screen.
7. **Probe.** A debug compute shader traces a ray straight down from the player's eye every 5 seconds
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
| 4 | Built-in look: ray traced water (waves, mirror reflections, Fresnel, sun glint, depth), RT ambient occlusion, custom sky, bloom, colour grading, coloured torch light with RT shadows | done |
| 5 | One-bounce global illumination: sunlight bounced off nearby blocks, coloured by them | done (2 rays/pixel + edge-aware spatial denoise) |
| 6 | DLSS Super Resolution and Render Scale | done |
| 7 | RTCraft shader packs: resource packs that restyle the built-in look (values + GLSL hooks), recompiled on reload | done |
| 8 | Lighting like path-traced renders: coloured light per light block (torch, soul, copper, redstone, amethyst, sculk, froglights...), light from the held item with RT shadows, dark caves and interiors, volumetric sun rays, sunlight through windows into interiors, coloured light through stained glass, moon with phases, faint moonlight shadows | done |
| 9 | LabPBR materials from resource packs: normal maps, smoothness/metal, emission, sky reflections and specular highlights from the sun, torches and the held light; wet glossy surfaces in rain | done (full blocks) |
| 9b | Partial blocks (slabs, stairs, fences, walls, doors, bars, chests) and blocks from other mods in the RT geometry; a clean view through glass and under water | done |
| 9c | Soft glow around the sun by day, with beams of light past trees and buildings that stand in front of it; textured and lit reflections of things off screen | done |
| 9d | Mobs and players (the local one too) in the RT: shadows, reflections in glass, ice and water also from off screen | done |
| 10 | Temporal accumulation for GI and light shafts, meshing on a worker thread | planned |

RTCraft is meant to be the shader itself, so integration with Iris shader packs is not planned; it has its own
shader packs instead (see below). When an Iris shader pack is active, RTCraft's graphics
switch off by themselves (ray tracing, sky, water, fog, DLSS, render scale, clear water and glass textures) and come
back when it is turned off.

Known limitations of the current geometry:

- Thin things without a body (torches, plants, rails) cast no shadows, and neither do particles and falling blocks.
- Mobs farther than 48 blocks away cast no shadow, and bounced light (GI) does not see mobs.
- Blocks drawn by special renderers (chests, some modded machines) are traced as the boxes of their outline.
- Section meshing runs on the client thread with a 3 ms per-tick budget; it should move to a worker.
- RT radius is 8 chunks (`-Drtcraft.radius=<chunks>`).

## Requirements

- Minecraft: Java Edition **26.4** with the Vulkan backend
- Fabric Loader ≥ 0.20.1, Fabric API
- A GPU and driver with Vulkan ray query support (NVIDIA RTX 20 series or newer, AMD RX 6000 or newer,
  Intel Arc)

## Options

In game: **Options → Video Settings → RTCraft (ray tracing)** has one **Shaders** button that sets how
advanced the graphics are:

| Shaders | What you get |
|---|---|
| Off | Vanilla look (DLSS and Render Scale still work) |
| Low | RT sun and moon shadows, RT ambient occlusion, coloured torch light, RT water, custom sky (colourful sky, round sun and moon, stars, soft clouds) |
| Medium | + global illumination (sunlight bounced off nearby blocks, tinted by them) and the cinematic look (bloom, richer colours, warm glow around the sun) |
| High (default) | Same, more rays per pixel: smoother shadows, AO, GI and under-water light |
| Ultra | Most rays per pixel |

Next to it there is a **Render Scale** slider: the world is drawn at a lower resolution and sharpened up to the window size, the
GUI stays sharp. On an RTX 5070 at 1920x1080 with all RT effects: 585 FPS at 100%, 944 FPS at 67%,
1262 FPS at 50%. On NVIDIA RTX cards there is also a **DLSS** button (Off, Quality, Balanced, Performance,
Ultra Perf.): DLSS Super Resolution renders the world at a lower resolution and rebuilds a sharp, anti-aliased
full-resolution image, which looks much better than the plain Render Scale at the same speed class. When DLSS is
on, its mode sets the render size and the slider is ignored. **Text Font** swaps the square pixel font for a
smooth, anti-aliased one: Fira Sans, Varela Round or Lato (all SIL Open Font License 1.1), or Off for the classic
font. With shaders on, water has depth (it fades to green-teal within a few blocks), mirror-like ray traced
reflections and a bright sun glint; under water the view darkens with depth and the sun shines through the waves
in ray traced light shafts (night vision and conduit power still brighten it as in vanilla). Everything is saved to `config/rtcraft.properties`;
Smooth Text, the clear water texture used by the shaders and **Clear Glass** (glass without the white streaks, which
look like dots from a distance) are built-in resource packs, so they also show up (and can be switched) in the
Resource Packs screen.

Advanced settings are JVM flags:

| JVM flag | Effect |
|---|---|
| `-Drtcraft.disable=true` | Never enable ray tracing |
| `-Drtcraft.radius=8` | RT radius around the player, in chunks |
| `-Drtcraft.noShadows=true` | Turn the shadow pass off |
| `-Drtcraft.shadowRays=6` | Shadow rays per pixel, overrides RT Quality (more = smoother penumbrae) |
| `-Drtcraft.shadowStrength=1.0` | How dark shadows are (0 = off) |
| `-Drtcraft.shadowSoftness=0.035` | Size of the light source (penumbra width) |
| `-Drtcraft.tint=1.0` | Warm/cool colour grading of lit and shadowed areas (0 = none) |
| `-Drtcraft.aoStrength=0.7` | Ray traced ambient occlusion strength (0 = off) |
| `-Drtcraft.aoRays=3` | AO rays per pixel, overrides RT Quality |
| `-Drtcraft.bloom=0.45` | Bloom strength |
| `-Drtcraft.lightShadows=1.0` | Strength of shadows from torches and other light blocks (0 = off) |
| `-Drtcraft.giStrength=1.6` | Strength of the bounced light when Global Illumination is on |
| `-Drtcraft.moonShadows=0.12` | Strength of moonlight shadows (sunlight = 1) |
| `-Drtcraft.handLight=true` | A torch, lantern or other light block held in either hand lights the surroundings |
| `-Drtcraft.pbr=true` | Read LabPBR normal and specular maps (`_n.png`, `_s.png`) from resource packs |
| `-Drtcraft.pbrRes=128` | Largest PBR map size kept on the GPU (bigger maps are scaled down) |
| `-Drtcraft.wetness=true` | Surfaces open to the sky get a glossy water film when it rains |
| `-Drtcraft.debug=0` | 1 = shadow mask, 2 = normals, 3 = sky exposure, 4 = water detection, 5 = AO, 6 = GI |

### PBR resource packs

RTCraft reads [LabPBR](https://shaderlabs.org/wiki/LabPBR_Material_Standard) resource packs: next to a block
texture such a pack has a normal map (`stone_n.png`: bumps and cracks) and a specular map (`stone_s.png`:
smoothness, metal, emission). With one enabled, stone and bricks get depth in torch light, polished and metal
blocks reflect the sky and show highlights, and emissive parts glow. Free examples: Pretty Realistic PBR,
Vanilla Mashup PBR, Vibrant PBR (Modrinth). Packs are never bundled with RTCraft. Maps apply to full blocks
for now (the same blocks that are in the RT geometry).

### Blocks from other mods

Nothing has to be configured. RTCraft reads the block models and textures that are loaded in the game, so blocks from
other mods (and from resource packs that change models) cast RT shadows in their real shape. Modded lamps light the
surroundings in the colour of their texture, and modded coloured glass tints the sunlight that passes through it.

## RTCraft DLSS (separate mod)

[dlss-mod/](dlss-mod/) is a small stand-alone mod that adds only **DLSS Super Resolution** to vanilla Minecraft
26.4 (Vulkan backend), with no ray tracing: a **DLSS** button at the bottom of Video Settings (Off, Quality,
Balanced, Performance, Ultra Perf.). It uses the same native bridge and the newest transformer models of the DLSS
SDK. With RTCraft installed it switches itself off, because RTCraft has DLSS built in. Build it with
`gradlew -p dlss-mod build` (jar in `dlss-mod/build/libs`); `gradlew -p dlss-mod runDlssTest` starts it in the
test world.

## Building

Requires JDK 25.

```sh
native\dlss\build.cmd   # optional, Windows: builds the DLSS bridge into build/native (see below)
./gradlew build          # jar in build/libs/
./gradlew runRtTest      # dev client that joins run/saves/rt-test directly
./gradlew runRtCapture   # same, saves before/after and debug screenshots to run/screenshots, then quits
```

`runRtCapture` also loads the small test mod in `src/testmod` (a lamp, coloured glass, a table and a lattice) to check
blocks from other mods; it is never part of the released jar. If `run/capture-only.txt` exists, only scenes whose name
starts with one of its lines are captured.

Watch the log for `RTCraft` lines: the self-test result and the periodic `RT world:` stats with the
probe result.

### Native files in the jar

| File | Where it comes from |
|---|---|
| `rtcraft_dlss.dll` | RTCraft's own bridge to DLSS. Source: [native/dlss/rtcraft_dlss.cpp](native/dlss/rtcraft_dlss.cpp) |
| `nvngx_dlss.dll` | NVIDIA DLSS 310.9.16, unmodified, from [NVIDIA/DLSS, tag v310.9.16](https://github.com/NVIDIA/DLSS/tree/v310.9.16/lib/Windows_x86_64/rel) |

[The build workflow](.github/workflows/build.yml) compiles the bridge, checks the SHA-256 of NVIDIA's file, builds both
mods and publishes the jars with their checksums. Licences of everything bundled are in [NOTICE.md](NOTICE.md).

You can check this yourself. The released jar is the file GitHub Actions built from the source, unchanged:

| RTCraft 0.2.0 | |
|---|---|
| Download | [release v0.2.0-mobs-reflections-sunlight](https://github.com/Uranium-q2/rtcraft/releases/tag/v0.2.0-mobs-reflections-sunlight) |
| Source | [the code at that tag](https://github.com/Uranium-q2/rtcraft/tree/v0.2.0-mobs-reflections-sunlight) |
| Build | [GitHub Actions run](https://github.com/Uranium-q2/rtcraft/actions/runs/49597687602) |
| SHA-256 of `rtcraft-0.2.0.jar` | `2ff6a13c47de0da0b4218f7a8af6dd8c8f5725177b23706410d534295b8340e8` |
| SHA-256 of `nvngx_dlss.dll` | `d00b5b0ab29c3ca101b70c3a5ecb3a01b7ef33766a3383a28a18623083e6123e` |

To get the checksum of a downloaded file on Windows, run `Get-FileHash rtcraft-0.2.0.jar` in PowerShell.

## Shader packs

RTCraft's look is built in, but it can be restyled with **RTCraft shader packs**: ordinary resource packs with an
`assets/rtcraft/shaderpack/` folder that change values (saturation, shadow colour, water colour, bloom, GI strength...)
and can replace a few GLSL functions (final colour grade, sky, lit surfaces, water). They run on top of RTCraft's
ray tracing, so every pack keeps RT shadows, GI, reflections and DLSS. A sample, **RTCraft Shader: Warm Film**, is in
the Resource Packs list. How to make one: [docs/shaderpacks.md](docs/shaderpacks.md).

RTCraft does not need Iris; Iris shader packs (OptiFine format) do not work with RTCraft's pipeline. If Iris is installed and a shader pack
is active, RTCraft turns its own passes off so the two do not fight. Shader packs are never bundled: their
licences generally forbid redistribution.

## License

LGPL-3.0-or-later. See `COPYING` and `COPYING.LESSER`. Bundled third-party files keep their own licences, listed in
[NOTICE.md](NOTICE.md); in particular, NVIDIA's `nvngx_dlss.dll` is not covered by the LGPL.
