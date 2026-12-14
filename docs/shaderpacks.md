# Making an RTCraft shader pack

**English** · [Polski](shaderpacks.pl.md)

RTCraft's look is built in: ray traced shadows, global illumination, water, sky, bloom and DLSS all work with no
pack. A shader pack is a resource pack that changes how that look is drawn: it adjusts values and can replace a few
GLSL functions. It does not replace the ray tracing itself, so every pack gets RT shadows, GI, reflections and DLSS
for free.

Iris shader packs (OptiFine format) do not work with RTCraft. An RTCraft pack is a small resource pack instead.

## Layout

```
MyPack/                        (folder or .zip in .minecraft/resourcepacks)
├── pack.mcmeta
└── assets/rtcraft/shaderpack/
    ├── settings.properties    values (all optional)
    ├── common.glsl            your helper functions (optional)
    ├── grade.glsl             final colour of every pixel (optional)
    ├── sky.glsl               sky colour (optional)
    ├── surface.glsl           lit blocks (optional)
    └── water.glsl             water surface (optional)
```

`pack.mcmeta` is a normal resource pack file (`"min_format": 104, "max_format": 104` for Minecraft 26.4). Turn the
pack on in **Options → Resource Packs**. With several packs, the top-most pack that has a file wins for that file.
The game recompiles RTCraft's shaders when resources reload (also **F3 + T**), which is handy while editing.

The mod ships a sample pack: **RTCraft Shader: Warm Film** in the Resource Packs list. Its files are in the mod
jar under `resourcepacks/shader_warm_film/`. Copy them as a starting point.

## settings.properties

```properties
# numbers become #defines: saturation -> RT_SATURATION
saturation = 1.2
contrast = 0.3
# three numbers become a vec3
shadowTint = 0.36, 0.42, 0.64
# read by the mod itself
bloom = 0.6
giStrength = 2.0
```

| Key | Default | What it does |
|---|---|---|
| `exposure` | `1.0` | Brightness multiplier before grading |
| `saturation` | `1.14` | Colour saturation in the final grade |
| `contrast` | `0.22` | S-curve contrast in the final grade (0 = none) |
| `shadowTint` | `0.40, 0.46, 0.62` | Colour multiplier of areas in sun shadow |
| `waterDeep` | `0.03, 0.12, 0.15` | Colour of deep water |
| `waterSunlit` | `0.03, 0.12, 0.11` | Extra colour of sunlit water |
| `waterAbsorption` | `1.1, 0.5, 0.42` | How fast water absorbs red, green, blue per block |
| `underwaterFog` | `0.08, 0.34, 0.36` | Colour of the haze when the camera is under water |
| `sunShafts` | `1.0` | Strength of the sun shafts in the air (0 = none) |
| `haze` | `0.12` | Aerial perspective: how much distant terrain fades into bright haze |
| `caustics` | `1.0` | Strength of the water caustics (0 = none) |
| `caveDarkness` | `0.55` | How much darker caves and roofed rooms get away from light sources (0 = vanilla) |
| `blockLight` | `1.0` | Strength of the coloured glow from torches, lanterns and the light held in hand |
| `indoorSun` | `1.8` | Brightness of sunlight that comes in through windows and openings (0 = off) |
| `bloom` | `0.45` | Bloom strength |
| `aoStrength` | `0.7` | Ray traced ambient occlusion strength |
| `giStrength` | `1.6` | Bounced light strength (when Global Illumination is on) |

Any other key becomes a define too (`myValue` → `#define RT_MY_VALUE <value>`), so you can add your own values and use them in your GLSL.

## Hooks

Each hook file defines one function. When a file is missing, the built-in function is used. Code runs inside
RTCraft's compute shaders (GLSL 4.60, Vulkan), so you can use:

- `pc.info.xy`: frame size in pixels; `pc.sky.w`: time in seconds; `pc.sky.rgb`: vanilla sky colour;
- `pc.light.xyz`: direction towards the sun (or the moon at night); `pc.params.x`: daylight strength 0..1;
- `pc.uw.x`: 1 when the camera is under water; `pc.uw.z`: night vision 0..1;
- `LUMA`, `sunColor()` and every `RT_*` value from settings.

**grade.glsl** (runs when Cinematic Look is on)

```glsl
vec3 rtGrade(vec3 c, ivec2 p) {
	// c: frame colour after bloom, p: pixel
	c *= RT_EXPOSURE;
	vec2 uv = (vec2(p) + 0.5) / vec2(pc.info.xy) - 0.5;
	return clamp(c, 0.0, 1.0) * (1.0 - 0.45 * dot(uv, uv)); // vignette
}
```

**sky.glsl**

```glsl
vec3 rtSky(vec3 c, vec3 V) {
	// c: RTCraft's sky colour, V: normalised view direction
	return c;
}
```

**surface.glsl**

```glsl
vec3 rtSurface(vec3 c, vec3 P, vec3 n, float shadow, float ao, vec3 gi) {
	// c: lit block colour, P: position relative to the camera, n: face normal,
	// shadow: 0 lit .. 1 in sun shadow, ao: 1 open .. 0 occluded, gi: bounced light colour
	return c;
}
```

**water.glsl**

```glsl
vec3 rtWater(vec3 c, vec3 P) {
	// c: shaded water colour (reflection, refraction, glint), P: surface point relative to the camera
	return c;
}
```

**common.glsl** is included before the hooks in every pass: put shared helper functions there. Keep its function
names unique (prefix them with your pack name) so they do not clash with RTCraft's own.

## Errors

If the pack does not compile, RTCraft keeps the built-in look and prints the first error in chat; the full
compiler output is in `logs/latest.log`. Line numbers in errors count from the start of your hook file.
