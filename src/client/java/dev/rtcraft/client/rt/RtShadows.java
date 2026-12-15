package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.rtcraft.client.RTCraftClient;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * Ray traced sun (and moon) shadows, applied to the main render target right after the level is drawn.
 *
 * <p>Two compute passes. <b>Trace</b>: reconstruct each pixel's world position from the depth buffer, estimate
 * its normal from neighbouring depths, and trace a few rays inside the sun's disc against the world TLAS; the
 * shadow amount, its strength and the normal go into a mask image. <b>Resolve</b>: a depth- and normal-aware
 * blur turns the noisy penumbrae smooth without leaking across block edges, then the colour is graded (cool,
 * darker shadows, slightly warm sunlight) into a work image that is copied back into the main colour target.
 * Pixels below the sky-exposure heightmap (caves, indoors) are left alone, because vanilla sky light already
 * darkens them and torch light must not be shadowed by the sun.
 */
public final class RtShadows implements AutoCloseable {
	private static volatile boolean enabled = !Boolean.getBoolean("rtcraft.noShadows");
	private static final int RAYS = Math.max(1, Integer.getInteger("rtcraft.shadowRays", 6));
	private static final float STRENGTH = Float.parseFloat(System.getProperty("rtcraft.shadowStrength", "1.0"));
	private static final float SOFTNESS = Float.parseFloat(System.getProperty("rtcraft.shadowSoftness", "0.04"));
	private static final float TINT = Float.parseFloat(System.getProperty("rtcraft.tint", "1.0"));
	/** 0 = normal, 1 = shadow mask, 2 = normals, 3 = shadow strength (daylight x sky exposure), 4 = water, 5 = AO, 6 = GI. */
	private static volatile int debug = Integer.getInteger("rtcraft.debug", 0);

	private static final int PUSH_BYTES = 256;
	private static final long START = System.nanoTime();

	public static void setEnabled(boolean on) { enabled = on; }
	public static void setDebugMode(int mode) { debug = mode; }

	private static final String COMMON = """
		#version 460
		#extension GL_EXT_ray_query : require
		#extension GL_EXT_buffer_reference : require
		#extension GL_EXT_buffer_reference_uvec2 : require
		layout(local_size_x = 8, local_size_y = 8) in;

		layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
		layout(set = 0, binding = 1) uniform sampler2D depthTex;
		layout(set = 0, binding = 2) uniform sampler2D colorTex;
		layout(set = 0, binding = 3, rgba8) uniform image2D outImg;
		layout(set = 0, binding = 4, std430) readonly buffer Heights { int top[]; } hm;
		layout(set = 0, binding = 5, rgba8) uniform image2D maskImg; // r: shadow, g: strength, ba: octahedral normal
		layout(set = 0, binding = 6, rgba8) uniform image2D aoImg;   // r: ambient occlusion (1 = open)
		layout(set = 0, binding = 7, rgba16f) uniform image2D bloomA; // quarter resolution
		layout(set = 0, binding = 8, rgba16f) uniform image2D bloomB;
		layout(set = 0, binding = 9, std430) readonly buffer Lights { int d[]; } lt; // light grid + light list (WorldAccel)
		// LabPBR: TLAS instance -> address of its section's face material words (WorldAccel.faceMaterials)
		layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer FaceMats { uint m[]; };
		layout(set = 0, binding = 10, std430) readonly buffer MatTable { uvec2 addr[]; } mt;
		layout(set = 0, binding = 11, rgba8) uniform readonly image2DArray pbrN; // RG normal, B AO, A height
		layout(set = 0, binding = 12, rgba8) uniform readonly image2DArray pbrS; // R smoothness, G F0/metal, B porosity, A emission
		layout(set = 0, binding = 13, rgba8) uniform image2D glassImg; // rgb: colour of the sunlight after stained glass

		// binding 1 and 2 above are the surface to light at each pixel, as chosen by the surface pass: the nearest thing
		// on screen, or what lies behind it where that is glass, ice, a particle... These are the game's own images:
		layout(set = 0, binding = 14) uniform sampler2D frontDepthTex;  // the finished level
		layout(set = 0, binding = 15) uniform sampler2D frontColorTex;
		layout(set = 0, binding = 16) uniform sampler2D opaqueDepthTex; // before translucent blocks were drawn
		layout(set = 0, binding = 17) uniform sampler2D opaqueColorTex;
		layout(set = 0, binding = 18, r32f) uniform image2D surfDepthImg;
		layout(set = 0, binding = 19, rgba8) uniform image2D surfColorImg;
		layout(set = 0, binding = 20, r32f) uniform image2D motionDepthImg; // depth of what dominates the pixel, for DLSS

		layout(set = 0, binding = 21) uniform accelerationStructureEXT entTlas; // mobs, players, items (EntityAccel)
		layout(set = 0, binding = 22, std430) readonly buffer EntQuads { uint e[]; } eq;
		layout(set = 0, binding = 23, rgba8) uniform readonly image2D entTex;

		layout(set = 0, binding = 24) uniform sampler2D blockAtlas; // the game's block textures

		vec2 entCorner(uint w) { return vec2(float(w & 0xFFFFu), float(w >> 16)) / 16.0; }

		// texel of the entity quad at a hit: prim is the triangle, bc its barycentrics
		vec4 entTexel(int prim, vec2 bc) {
			int b = (prim >> 1) * 8;
			vec2 c0 = entCorner(eq.e[b]), c2 = entCorner(eq.e[b + 2]);
			vec2 t = (prim & 1) == 0 ? c0 + (entCorner(eq.e[b + 1]) - c0) * bc.x + (c2 - c0) * bc.y
				: c0 + (c2 - c0) * bc.x + (entCorner(eq.e[b + 3]) - c0) * bc.y;
			return imageLoad(entTex, clamp(ivec2(t), ivec2(0), ivec2(2047)));
		}

		vec3 entNormal(int prim) {
			uint n = eq.e[(prim >> 1) * 8 + 6];
			return normalize(vec3(float(n & 255u), float((n >> 8) & 255u), float((n >> 16) & 255u)) / 127.5 - 1.0);
		}

		// Is the way blocked by an entity? self: count the local player too
		bool entBlocked(vec3 o, vec3 d, float tmin, float tmax, bool self) {
			if (tmax <= tmin) return false;
			rayQueryEXT q;
			rayQueryInitializeEXT(q, entTlas, gl_RayFlagsTerminateOnFirstHitEXT, 0xFF, o, tmin, d, tmax);
			while (rayQueryProceedEXT(q)) {
				if (rayQueryGetIntersectionTypeEXT(q, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
				int prim = rayQueryGetIntersectionPrimitiveIndexEXT(q, false);
				if (!self && (eq.e[(prim >> 1) * 8 + 7] & 1u) != 0u) continue;
				if (entTexel(prim, rayQueryGetIntersectionBarycentricsEXT(q, false)).a > 0.1) rayQueryConfirmIntersectionEXT(q);
			}
			return rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT;
		}

		// Nearest entity hit: its distance (or -1), triangle and texture colour. hidden: count the player's own body in
		// first person too, which is not on screen
		float entHit(vec3 o, vec3 d, float tmin, float tmax, bool hidden, out int prim, out vec4 tex) {
			prim = 0;
			tex = vec4(0.0);
			rayQueryEXT q;
			rayQueryInitializeEXT(q, entTlas, gl_RayFlagsNoneEXT, 0xFF, o, tmin, d, tmax);
			while (rayQueryProceedEXT(q)) {
				if (rayQueryGetIntersectionTypeEXT(q, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
				int c = rayQueryGetIntersectionPrimitiveIndexEXT(q, false);
				if (!hidden && (eq.e[(c >> 1) * 8 + 7] & 2u) != 0u) continue;
				if (entTexel(c, rayQueryGetIntersectionBarycentricsEXT(q, false)).a > 0.1)
					rayQueryConfirmIntersectionEXT(q);
			}
			if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) return -1.0;
			prim = rayQueryGetIntersectionPrimitiveIndexEXT(q, true);
			tex = entTexel(prim, rayQueryGetIntersectionBarycentricsEXT(q, true));
			return rayQueryGetIntersectionTEXT(q, true);
		}

		// sunlight through stained glass: every glass face the ray crosses filters it by that glass's colour
		vec3 glassTint(vec3 o, vec3 d, float tmax) {
			vec3 T = vec3(1.0);
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsNoneEXT, 0x02, o, 0.0, d, tmax);
			int n = 0;
			while (rayQueryProceedEXT(q)) {
				if (rayQueryGetIntersectionTypeEXT(q, false) != gl_RayQueryCandidateIntersectionTriangleEXT) continue;
				uvec2 a = mt.addr[rayQueryGetIntersectionInstanceCustomIndexEXT(q, false)];
				if (a == uvec2(0u) || ++n > 16) continue;
				uint c = FaceMats(a).m[rayQueryGetIntersectionPrimitiveIndexEXT(q, false) >> 1];
				vec3 gc = vec3(float((c >> 16) & 255u), float((c >> 8) & 255u), float(c & 255u)) / 255.0;
				// each glass block has an entry and an exit face: sqrt keeps one block = one colour filter,
				// pushed towards saturation so thin coloured glass still throws a clearly coloured patch
				vec3 sat = clamp(mix(vec3(dot(gc, vec3(0.299, 0.587, 0.114))), gc, 1.6), 0.0, 1.0);
				T *= sqrt(mix(vec3(1.0), sat, 0.85));
			}
			return T;
		}

		layout(push_constant) uniform Push {
			mat4 invViewProj; // clip -> camera-relative world
			vec4 cam;         // xyz: camera position relative to the TLAS origin, w: water on
			vec4 light;       // xyz: direction towards the light, w: tan of the light's angular radius
			vec4 params;      // x: strength (daylight, rain), y: traced radius in blocks, z: debug mode, w: tint
			ivec4 info;       // x, y: size, z: rays per pixel, w: 0 = no heightmap, else 1 + (noise frame << 8)
			vec4 sky;         // rgb: sky colour, w: time in seconds
			vec4 extra;       // x: AO strength, y: bloom strength, z: AO rays, w: colour grading on
			vec4 extra2;      // x: 1 when the light is the sun (0 for the moon), y: custom sky on, z: light grid valid, w: block light shadow strength
			vec4 sunDir;      // xyz: direction towards the sun (also below the horizon), w: camera world Y
			vec4 world;       // x, y: camera world X/Z (wrapped), z: render distance in blocks, w: rain brightness
			vec4 uw;          // x: camera under water, y: world Y of that water's surface, z: night vision 0..1, w: GI strength (0 = off)
			vec4 quality;     // x: GI rays per pixel, y: under-water light shaft steps, z: hand light level, w: hand light RGB bits
			vec4 moon;        // x: moon phase angle (0 = full, pi = new), y: PBR maps on, z: PBR map size, w: rain wetness 0..1
		} pc;

		const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

		// interleaved gradient noise: stable per pixel, low discrepancy between neighbours
		float hash2(vec2 p) {
			uvec2 q = uvec2(ivec2(p)) * uvec2(1597334673u, 3812015801u);
			uint n = (q.x ^ q.y) * 1597334673u;
			n ^= n >> 16;
			return float(n) * (1.0 / 4294967295.0);
		}
		float hash3(vec3 p) {
			uvec3 q = uvec3(ivec3(p)) * uvec3(1597334673u, 3812015801u, 2798796415u);
			uint n = (q.x ^ q.y ^ q.z) * 1597334673u;
			n ^= n >> 16;
			return float(n) * (1.0 / 4294967295.0);
		}
		float vnoise(vec2 x) {
			vec2 i = floor(x), f = fract(x);
			f = f * f * (3.0 - 2.0 * f);
			return mix(mix(hash2(i), hash2(i + vec2(1, 0)), f.x), mix(hash2(i + vec2(0, 1)), hash2(i + vec2(1, 1)), f.x), f.y);
		}
		// With DLSS the pattern moves every frame, so its history averages the grain out; a pattern fixed to the
		// low-resolution pixels would be rebuilt as dots. Without DLSS it stands still (nothing would average it).
		float ign(vec2 p) {
			p += 5.588238 * float(pc.info.w >> 8);
			return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
		}

		// sunlight colour: golden near the horizon, near white at noon
		vec3 sunColor() {
			return mix(vec3(1.0, 0.56, 0.26), vec3(1.0, 0.95, 0.86), smoothstep(0.05, 0.45, pc.light.y));
		}

		vec3 viewPos(ivec2 p) {
			float d = texelFetch(depthTex, p, 0).r;
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
			vec4 w = pc.invViewProj * vec4(ndc, d, 1.0);
			return w.xyz / w.w;
		}

		// camera-relative position of pixel p at depth d
		vec3 posAt(ivec2 p, float d) {
			vec4 w = pc.invViewProj * vec4((vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0, d, 1.0);
			return w.xyz / w.w;
		}

		// at least how opaque a layer must be to turn the colour b into f
		float layerAlpha(vec3 b, vec3 f) {
			vec3 up = (f - b) / max(1.0 - b, 0.06), dn = (b - f) / max(b, 0.06);
			return clamp(max(max(max(up.r, up.g), up.b), max(max(dn.r, dn.g), dn.b)), 0.0, 1.0);
		}

		// the water layer the game blends over what is below: the clear_water pack draws a flat 0.85 grey at
		// alpha 0.35, tinted by the biome water colour (default #3F76E4)
		const float WATER_A = 0.35;
		const vec3 WATER_C = 0.85 * vec3(0.247, 0.463, 0.894);
		const vec3 NV_SEA = vec3(0.07, 0.19, 0.29); // the sea after dark with night vision

		vec2 octEncode(vec3 n) {
			n /= abs(n.x) + abs(n.y) + abs(n.z);
			vec2 e = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * vec2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
			return e * 0.5 + 0.5;
		}

		vec3 octDecode(vec2 e) {
			e = e * 2.0 - 1.0;
			vec3 n = vec3(e, 1.0 - abs(e.x) - abs(e.y));
			float t = max(-n.z, 0.0);
			n.xy += vec2(n.x >= 0.0 ? -t : t, n.y >= 0.0 ? -t : t);
			return normalize(n);
		}
		// How enclosed a point is (0 = open sky, 1 = cave / closed room), from the column heights: the column
		// above it and 8 around it (3 blocks away). An overhang, a tree or a shore cliff covers only some of
		// them, so the sun is still traced there and its shadow falls at the sun's angle, not straight down.
		float enclosure(vec3 hp) {
			if (pc.info.w == 0) return 0.0;
			int R = int(pc.params.y);
			int N = R * 2 + 16;
			float covered = 0.0, n = 0.0;
			for (int i = 0; i < 9; i++) {
				vec2 o = i == 0 ? vec2(0.0) : vec2(cos(float(i) * 0.785398), sin(float(i) * 0.785398)) * 3.0;
				ivec2 hc = ivec2(floor(hp.xz + o)) + R;
				if (any(lessThan(hc, ivec2(0))) || any(greaterThanEqual(hc, ivec2(N)))) continue;
				float above = float(hm.top[hc.y * N + hc.x]) - hp.y;
				// a roof far up (floating build, high canopy) still lets sky light in from the sides
				covered += smoothstep(1.5, 6.0, above) * (1.0 - smoothstep(16.0, 32.0, above)) * (i == 0 ? 2.0 : 1.0);
				n += i == 0 ? 2.0 : 1.0;
			}
			return n > 0.0 ? smoothstep(0.35, 0.9, covered / n) : 0.0;
		}

		// Is P (camera-relative, rel: relative to the TLAS origin) water seen from above? If it lies in a water column
		// (heightmap water plane, still water tops sit at y + 8/9) below the surface, intersect the view ray with
		// the surface plane to get the real water point Pw (camera-relative).
		bool findWater(vec3 P, vec3 rel, out vec3 Pw) {
			Pw = P;
			if (pc.info.w == 0) return false;
			int R = int(pc.params.y);
			int N = R * 2 + 16;
			ivec2 hc = ivec2(floor(rel.xz)) + R;
			if (any(lessThan(hc, ivec2(0))) || any(greaterThanEqual(hc, ivec2(N)))) return false;
			int top = hm.top[N * N + hc.y * N + hc.x];
			if (top < -100000000) return false;
			int lower = hm.top[2 * N * N + hc.y * N + hc.x]; // a second water surface below (the sea under a tank)
			if (lower > -100000000 && rel.y <= float(lower) + 1.049) top = lower;
			float surf = float(top) + 0.889;
			if (rel.y > surf + 0.16 || pc.cam.y <= surf + 0.02) return false; // above the water, or camera underwater
			vec3 V = normalize(P);
			if (V.y > -1e-4) return false;
			Pw = V * ((surf - pc.cam.y) / V.y);
			return true;
		}

		// Is the column at rel (relative to the TLAS origin) in the traced area, with its chunk loaded?
		bool mapped(vec3 rel) {
			int R = int(pc.params.y);
			int N = R * 2 + 16;
			ivec2 hc = ivec2(floor(rel.xz)) + R;
			if (pc.info.w == 0 || any(lessThan(hc, ivec2(0))) || any(greaterThanEqual(hc, ivec2(N)))) return false;
			return hm.top[hc.y * N + hc.x] > -100000000;
		}

		// The sea past the traced area, for the view through glass: continues the water level found at the area's edge.
		bool farWater(vec3 P, out vec3 Pw) { // P may also be just a far point along the view ray
			Pw = P;
			if (pc.info.w == 0) return false;
			int R = int(pc.params.y);
			int N = R * 2 + 16;
			vec2 rel = P.xz + pc.cam.xz, c = vec2(8.0);
			vec2 o = rel - c;
			ivec2 hc = clamp(ivec2(floor(c + o * (float(R) + 7.0) / max(max(abs(o.x), abs(o.y)), 1e-3))) + R, ivec2(0), ivec2(N - 1));
			int top = hm.top[N * N + hc.y * N + hc.x];
			float surf = float(top) + 0.889;
			if (top < -100000000 || P.y + pc.cam.y > surf || pc.cam.y <= surf + 0.02 || P.y > -1e-3) return false;
			Pw = P * ((surf - pc.cam.y) / P.y);
			return true;
		}

		//@@RTCRAFT_PACK@@
		""";

	private static final String PACK_MARKER = "//@@RTCRAFT_PACK@@";

	/** Built-in values and hook functions; a shader pack's #defines and hooks (inserted before this) take precedence. */
	private static final String PACK_DEFAULTS = """
		#ifndef RT_EXPOSURE
		#define RT_EXPOSURE 1.0
		#endif
		#ifndef RT_SATURATION
		#define RT_SATURATION 1.14
		#endif
		#ifndef RT_CONTRAST
		#define RT_CONTRAST 0.22
		#endif
		#ifndef RT_SHADOW_TINT
		#define RT_SHADOW_TINT vec3(0.40, 0.46, 0.62)
		#endif
		#ifndef RT_WATER_DEEP
		#define RT_WATER_DEEP vec3(0.03, 0.12, 0.15)
		#endif
		#ifndef RT_WATER_SUNLIT
		#define RT_WATER_SUNLIT vec3(0.03, 0.12, 0.11)
		#endif
		#ifndef RT_WATER_ABSORPTION
		#define RT_WATER_ABSORPTION vec3(1.1, 0.5, 0.42)
		#endif
		#ifndef RT_UNDERWATER_FOG
		#define RT_UNDERWATER_FOG vec3(0.08, 0.34, 0.36)
		#endif
		#ifndef RT_SUN_SHAFTS
		#define RT_SUN_SHAFTS 1.0
		#endif
		#ifndef RT_INDOOR_SUN
		#define RT_INDOOR_SUN 1.8
		#endif
		#ifndef RT_CAVE_DARKNESS
		#define RT_CAVE_DARKNESS 0.55
		#endif
		#ifndef RT_BLOCK_LIGHT
		#define RT_BLOCK_LIGHT 1.0
		#endif
		#ifndef RT_HAZE
		#define RT_HAZE 0.12
		#endif
		#ifndef RT_CAUSTICS
		#define RT_CAUSTICS 0.0
		#endif
		""";

	private static final String PACK_DEFAULT_HOOKS = """

		#ifndef RT_HAS_GRADE
		vec3 rtGrade(vec3 c, ivec2 p) {
			c = max(c, 0.0) * RT_EXPOSURE;
			float l = dot(c, LUMA);
			c = max(mix(vec3(l), c, RT_SATURATION), 0.0);
			c = clamp(c, 0.0, 1.0);
			return mix(c, c * c * (3.0 - 2.0 * c), RT_CONTRAST);
		}
		#endif
		#ifndef RT_HAS_SKY
		vec3 rtSky(vec3 c, vec3 V) { return c; }
		#endif
		#ifndef RT_HAS_SURFACE
		vec3 rtSurface(vec3 c, vec3 P, vec3 n, float shadow, float ao, vec3 gi) { return c; }
		#endif
		#ifndef RT_HAS_WATER
		vec3 rtWater(vec3 c, vec3 P) { return c; }
		#endif
		""";

	/**
	 * Picks the surface every later pass lights. Glass, ice and the water surface seen from below write depth, so they
	 * used to be lit like a wall: the pane's own shadow, occlusion and ray noise lay over the whole view through it. Here
	 * such pixels get the depth and colour of what is behind, and the resolve pass puts the layer back on top
	 * afterwards. Water seen from above stays the surface itself (it has its own shading).
	 */
	private static final String SURFACE = COMMON + """
		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			if (p.x >= pc.info.x || p.y >= pc.info.y) return;
			float df = texelFetch(frontDepthTex, p, 0).r, db = texelFetch(opaqueDepthTex, p, 0).r;
			vec4 cf = texelFetch(frontColorTex, p, 0);
			float d = df, md = df;
			vec4 c = cf;
			if (df > db * 1.0005 + 1e-9) { // reversed Z: something translucent is in front
				vec3 Pf = posAt(p, df), Pw;
				// past the traced area nothing tells glass from the sea: keep the front, so the far sea fades into the haze
				if (mapped(Pf + pc.cam.xyz) && !findWater(Pf, Pf + pc.cam.xyz, Pw)) {
					vec4 cb = texelFetch(opaqueColorTex, p, 0);
					d = db;
					c = vec4(cb.rgb, cf.a);
					if (layerAlpha(cb.rgb, cf.rgb) < 0.6) md = db;
					// water further back, behind the glass: that is the surface then, with the game's water layer on it
					if (db > 0.0) {
						vec3 Pb = posAt(p, db);
						bool w = mapped(Pb + pc.cam.xyz) ? findWater(Pb, Pb + pc.cam.xyz, Pw) : farWater(Pb, Pw);
						if (w && length(Pw) > length(Pf) + 0.02 && length(Pw) < length(Pb)) {
							vec4 clip = inverse(pc.invViewProj) * vec4(Pw, 1.0);
							d = clip.z / clip.w;
							c.rgb = mix(c.rgb, WATER_C, WATER_A);
						}
					} else {
						// no sea floor drawn that far out: the water surface is still there
						vec3 Pb = normalize(posAt(p, 1e-5)) * 4096.0;
						if (farWater(Pb, Pw) && length(Pw.xz) < pc.world.z && !mapped(Pw + pc.cam.xyz)) {
							vec4 clip = inverse(pc.invViewProj) * vec4(Pw, 1.0);
							d = clip.z / clip.w;
							c.rgb = mix(c.rgb, WATER_C, WATER_A);
						}
					}
				}
			} else if (df <= 0.0) {
				c = vec4(texelFetch(opaqueColorTex, p, 0).rgb, cf.a); // sky; rain in front of it goes back on top later
			}
			imageStore(surfDepthImg, p, vec4(d));
			imageStore(surfColorImg, p, c);
			imageStore(motionDepthImg, p, vec4(md));
		}
		""";

	private static final String TRACE = COMMON + """

		vec3 pickDelta(vec3 a, vec3 b, bool aOk, bool bOk) {
			if (!aOk) return b;
			if (!bOk) return a;
			return dot(a, a) < dot(b, b) ? a : b;
		}

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			ivec2 size = pc.info.xy;
			if (p.x >= size.x || p.y >= size.y) return;

			float depth = texelFetch(depthTex, p, 0).r;
			if (depth <= 0.0) { // reversed Z: 0 is the far plane / sky
				imageStore(maskImg, p, vec4(0.0, 0.0, 0.5, 0.5));
				imageStore(aoImg, p, vec4(1.0));
				return;
			}

			vec3 P = viewPos(p);
			vec3 dx = pickDelta(viewPos(p + ivec2(1, 0)) - P, P - viewPos(p - ivec2(1, 0)), p.x + 1 < size.x, p.x > 0);
			vec3 dy = pickDelta(viewPos(p + ivec2(0, 1)) - P, P - viewPos(p - ivec2(0, 1)), p.y + 1 < size.y, p.y > 0);
			vec3 n = cross(dx, dy);
			n = dot(n, n) > 0.0 ? normalize(n) : -normalize(P);
			if (dot(n, P) > 0.0) n = -n; // face the camera
			vec3 an = abs(n);
			float m = max(an.x, max(an.y, an.z));
			bool blockFace = m > 0.92;
			if (blockFace) n = an.x == m ? vec3(sign(n.x), 0, 0) : an.y == m ? vec3(0, sign(n.y), 0) : vec3(0, 0, sign(n.z));

			// a mob or player under this pixel: take the real normal of its model
			{
				vec3 eye = posAt(p, 1.0);
				float dp = length(P - eye);
				int prim;
				vec4 tx;
				float tol = 0.1 + dp * 0.004;
				float t = dp < 64.0 ? entHit(eye + pc.cam.xyz, (P - eye) / max(dp, 1e-4), max(dp - tol, 0.0), dp + tol, false, prim, tx) : -1.0;
				if (t > 0.0) {
					n = entNormal(prim);
					if (dot(n, P) > 0.0) n = -n;
					blockFace = true;
				}
			}

			vec3 rel = P + pc.cam.xyz;
			float R = pc.params.y;
			vec2 h = abs(rel.xz - 8.0);
			float fade = 1.0 - smoothstep(R - 24.0, R - 2.0, max(h.x, h.y));

			float sky = 1.0;
			if (pc.info.w != 0) {
				int N = int(R) * 2 + 16;
				sky = 1.0 - enclosure(rel + n * 0.5); // the air in front of walls and tree trunks
			}
			float k = pc.params.x * fade * sky;

			float shadow = 0.0;
			if (k > 0.001) {
				// back faces trace too: a solid block shadows its own far side, while thin geometry that is
				// not in the TLAS (grass, flowers, entities) stays lit and keeps vanilla shading
				vec3 L = pc.light.xyz;
				vec3 o = rel + n * (0.01 + 0.0008 * length(P));
				vec3 t = normalize(abs(L.y) < 0.99 ? cross(L, vec3(0, 1, 0)) : cross(L, vec3(1, 0, 0)));
				vec3 b = cross(L, t);
				int rays = pc.info.z;
				float noise = ign(vec2(p));
				float hits = 0.0;
				for (int i = 0; i < rays; i++) {
					float rr = sqrt((float(i) + noise) / float(rays));
					float a = float(i) * 2.39996323 + noise * 6.2831853;
					vec3 dir = normalize(L + (t * cos(a) + b * sin(a)) * (rr * pc.light.w));
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, o, 0.0, dir, 320.0);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT || entBlocked(o, dir, 0.03, 64.0, true)) hits += 1.0;
				}
				shadow = hits / float(rays);
			}

			// ray traced ambient occlusion: short cosine-distributed rays, closer hits occlude more
			float ao = 1.0;
			int aoRays = int(pc.extra.z);
			// only on block faces: grass, flowers and mobs are not in the TLAS and their depth normals are noisy
			if (fade > 0.0 && aoRays > 0 && blockFace) {
				vec3 t1 = normalize(abs(n.y) < 0.99 ? cross(n, vec3(0, 1, 0)) : cross(n, vec3(1, 0, 0)));
				vec3 b1 = cross(n, t1);
				vec3 o = rel + n * (0.02 + 0.0008 * length(P));
				float noise = ign(vec2(p) + vec2(17.0, 59.0));
				const float REACH = 2.5;
				float occ = 0.0;
				for (int i = 0; i < aoRays; i++) {
					float u = (float(i) + noise) / float(aoRays);
					float r = sqrt(u);
					float a = float(i) * 2.39996323 + noise * 6.2831853;
					vec3 dir = normalize(t1 * (cos(a) * r) + b1 * (sin(a) * r) + n * sqrt(max(1.0 - u, 0.0)));
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0x01, o, 0.0, dir, REACH);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
						occ += 1.0 - rayQueryGetIntersectionTEXT(q, true) / REACH;
					} else {
						int ep;
						vec4 et;
						float te = entHit(o, dir, 0.02, REACH, false, ep, et);
						if (te > 0.0) occ += 1.0 - te / REACH;
					}
				}
				ao = 1.0 - occ / float(aoRays) * fade;
			}
			// one-bounce global illumination: sunlight that hits nearby blocks and bounces onto this pixel.
			// The bounce colour comes from the screen where the hit point is visible, else a neutral albedo.
			vec3 gi = vec3(0.0);
			int GI_RAYS = int(pc.quality.x);
			if (GI_RAYS > 0 && pc.uw.w > 0.0 && fade > 0.0 && blockFace && pc.params.x > 0.001) {
				vec3 t1 = normalize(abs(n.y) < 0.99 ? cross(n, vec3(0, 1, 0)) : cross(n, vec3(1, 0, 0)));
				vec3 b1 = cross(n, t1);
				vec3 o = rel + n * (0.02 + 0.0008 * length(P));
				float noise = ign(vec2(p) + vec2(41.0, 7.0));
				mat4 viewProj = inverse(pc.invViewProj);
				const float GI_REACH = 24.0;
				for (int i = 0; i < GI_RAYS; i++) {
					float u = fract((float(i) + noise) / float(GI_RAYS) + 0.37 * float(i));
					float r = sqrt(u);
					float a = float(i) * 2.39996323 + fract(noise * 7.31) * 6.2831853;
					vec3 dir = normalize(t1 * (cos(a) * r) + b1 * (sin(a) * r) + n * sqrt(max(1.0 - u, 0.0)));
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0x01, o, 0.0, dir, GI_REACH);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) continue;
					float th = rayQueryGetIntersectionTEXT(q, true);
					vec3 H = o + dir * th;
					// the face direction comes with the geometry; slanted faces: the axis closest to a grid plane
					vec3 fr = abs(H - round(H));
					vec3 nh = fr.x < fr.y && fr.x < fr.z ? vec3(-sign(dir.x), 0, 0)
						: fr.y < fr.z ? vec3(0, -sign(dir.y), 0) : vec3(0, 0, -sign(dir.z));
					uvec2 ma = mt.addr[rayQueryGetIntersectionInstanceCustomIndexEXT(q, true)];
					if (ma != uvec2(0u)) {
						uint fd = (FaceMats(ma).m[(rayQueryGetIntersectionPrimitiveIndexEXT(q, true) >> 1) * 3] >> 16) & 7u;
						if (fd > 0u) {
							int ax = int(fd - 1u) >> 1;
							nh = vec3(0.0);
							nh[ax] = -sign(dir[ax]);
						}
					}
					float ndl = dot(nh, pc.light.xyz);
					if (ndl <= 0.0) continue;
					rayQueryEXT sq;
					rayQueryInitializeEXT(sq, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, H + nh * 0.02, 0.0, pc.light.xyz, 256.0);
					while (rayQueryProceedEXT(sq)) {}
					if (rayQueryGetIntersectionTypeEXT(sq, true) != gl_RayQueryCommittedIntersectionNoneEXT) continue;
					vec3 albedo = vec3(0.42, 0.40, 0.36);
					vec3 Hc = H - pc.cam.xyz;
					vec4 clip = viewProj * vec4(Hc + nh * 0.05, 1.0);
					if (clip.w > 0.0) {
						vec2 uv = clip.xy / clip.w * 0.5 + 0.5;
						ivec2 sp = ivec2(uv * vec2(size));
						if (all(greaterThanEqual(sp, ivec2(0))) && all(lessThan(sp, size)) && texelFetch(depthTex, sp, 0).r > 0.0) {
							vec3 seen = viewPos(sp);
							if (length(seen - Hc) < 0.35 + 0.01 * length(Hc)) {
								vec3 sc = texelFetch(colorTex, sp, 0).rgb;
								// vanilla already lit that texel: take its hue and a sane brightness as the albedo
								albedo = sc / max(max(sc.r, max(sc.g, sc.b)), 0.25) * clamp(dot(sc, LUMA) * 1.4, 0.15, 0.75);
							}
						}
					}
					gi += albedo * ndl * (1.0 - smoothstep(GI_REACH * 0.6, GI_REACH, th));
				}
				gi *= sunColor() * pc.params.x * fade / float(GI_RAYS);
			}
			imageStore(maskImg, p, vec4(shadow, k, octEncode(n)));
			// indoors (no sky above) the sun pass leaves vanilla light alone; sunlight still comes in through
			// windows, doors and holes: trace it and store how much of this surface it reaches
			float inSun = 0.0;
			float kOpen = pc.params.x * fade;
			vec3 so = rel + n * (0.01 + 0.0008 * length(P));
			if (kOpen > 0.001 && sky < 0.999 && pc.extra2.x > 0.5 && dot(n, pc.light.xyz) > 0.0 && RT_INDOOR_SUN > 0.0) {
				vec3 L = pc.light.xyz;
				vec3 t = normalize(abs(L.y) < 0.99 ? cross(L, vec3(0, 1, 0)) : cross(L, vec3(1, 0, 0)));
				vec3 b = cross(L, t);
				float noise = ign(vec2(p) + vec2(41.0, 7.0));
				float lit = 0.0;
				for (int i = 0; i < 2; i++) {
					float rr = sqrt((float(i) + noise) / 2.0);
					float a = float(i) * 2.39996323 + noise * 6.2831853;
					vec3 dir = normalize(L + (t * cos(a) + b * sin(a)) * (rr * pc.light.w));
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, so, 0.0, dir, 320.0);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT && !entBlocked(so, dir, 0.03, 64.0, true)) lit += 0.5;
				}
				inSun = lit * (1.0 - sky) * kOpen;
			}
			vec3 gt = vec3(1.0);
			if ((k > 0.001 && shadow < 0.999) || inSun > 0.0) {
				// a jittered direction within a wide cone: light scattered by the glass blurs the coloured patch,
				// more the further it falls from the window (the resolve pass averages the jitter)
				vec3 L = pc.light.xyz;
				vec3 t = normalize(abs(L.y) < 0.99 ? cross(L, vec3(0, 1, 0)) : cross(L, vec3(1, 0, 0)));
				vec3 b = cross(L, t);
				float a = ign(vec2(p) + vec2(13.0, 29.0)) * 6.2831853;
				float rr = sqrt(ign(vec2(p.yx) + vec2(71.0, 3.0))) * 0.12;
				gt = glassTint(so, normalize(L + (t * cos(a) + b * sin(a)) * rr), 320.0);
			}
			imageStore(glassImg, p, vec4(gt, inSun));
			imageStore(aoImg, p, vec4(ao, clamp(gi, 0.0, 1.0)));
		}
		""";

	private static final String RESOLVE = COMMON + """
		// ---------------------------------------------------------------- block lights (torches, lanterns...)
		// shade: how much of the reaching light is blocked, tint: colour of the visible light, wsum: total reach
		void blockLights(vec3 S, vec3 n, out float shade, out vec3 tint, out float wsum, out vec3 ldir) {
			shade = 0.0; tint = vec3(1.0); wsum = 0.0; ldir = n;
			vec3 dirAcc = vec3(0.0);
			if (pc.extra2.z < 0.5) return;
			int R = int(pc.params.y);
			int cxz = (R * 2 + 16) / 8;
			ivec3 g = ivec3(floor((S.x + float(R)) / 8.0), floor((S.y + 64.0) / 8.0), floor((S.z + float(R)) / 8.0));
			if (any(lessThan(g, ivec3(0))) || g.x >= cxz || g.z >= cxz || g.y >= 16) return;
			int base = ((g.y * cxz + g.z) * cxz + g.x) * 9;
			int lightsAt = cxz * cxz * 16 * 9;
			int cnt = lt.d[base];
			float lit = 0.0;
			vec3 col = vec3(0.0);
			int traced = 0;
			// lights past the traced budget take the average visibility of the traced ones: counting them as fully
			// visible made hard-edged dark shapes where the set of traced lights changes between neighbours
			float tW = 0.0, tLit = 0.0, uW = 0.0;
			vec3 uCol = vec3(0.0);
			for (int i = 0; i < cnt; i++) {
				int o = lightsAt + lt.d[base + 1 + i] * 8;
				vec3 L = vec3(intBitsToFloat(lt.d[o]), intBitsToFloat(lt.d[o + 1]), intBitsToFloat(lt.d[o + 2]));
				float e = intBitsToFloat(lt.d[o + 3]);
				vec3 dv = L - S;
				float dist = length(dv);
				if (dist >= e) continue;
				vec3 ld = dv / max(dist, 1e-3);
				float w = (e - dist) / 15.0 * (0.35 + 0.65 * max(dot(n, ld), 0.0));
				if (w <= 0.01) continue;
				vec3 lc = vec3(intBitsToFloat(lt.d[o + 4]), intBitsToFloat(lt.d[o + 5]), intBitsToFloat(lt.d[o + 6]));
				wsum += w;
				if (dist <= 0.9) { lit += w; col += lc * w; dirAcc += ld * w; continue; }
				if (traced >= 6) { uW += w; uCol += lc * w; dirAcc += ld * (w * 0.5); continue; }
				traced++;
				float v = 1.0;
				rayQueryEXT q;
				// stop at the light block's own surface: a full-block light (sea lantern, glowstone) would otherwise
				// shadow itself towards its corners and paint star shapes on nearby walls
				vec3 ald = abs(ld);
				float exitT = 0.5 / max(ald.x, max(ald.y, ald.z));
				rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, S + n * 0.03, 0.0, ld, max(dist - exitT - 0.05, 0.0));
				while (rayQueryProceedEXT(q)) {}
				if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT
					|| entBlocked(S + n * 0.02, ld, 0.03, dist - exitT, true)) v = 0.0;
				tW += w;
				tLit += w * v;
				dirAcc += ld * (w * v);
				lit += w * v;
				col += lc * (w * v);
			}
			float vis = tW > 0.0 ? tLit / tW : 1.0;
			lit += uW * vis;
			col += uCol * vis;
			if (dot(dirAcc, dirAcc) > 1e-6) ldir = normalize(dirAcc);
			shade = wsum > 0.0 ? 1.0 - lit / wsum : 0.0;
			tint = lit > 0.0 ? col / lit : vec3(1.0);
		}

		// ---------------------------------------------------------------- custom sky
		// integer hashes (sin-based ones lose precision far from the origin and show straight seams)
		// water caustics: sunlight focused by the moving waves into bright wobbly lines on what lies under water.
		// x: world XZ of the lit point, already shifted along the sun ray up to the surface
		float caustic(vec2 x, float t) {
			vec2 a = x * 0.6 + vec2(t * 0.11, t * 0.07);
			float n1 = vnoise(a);
			float n2 = vnoise(x * 0.83 - vec2(t * 0.09, -t * 0.12) + n1 * 1.3);
			float r = 1.0 - abs(n2 * 2.0 - 1.0);
			float r2 = 1.0 - abs(vnoise(x * 1.7 + vec2(-t * 0.15, t * 0.05) + n2) * 2.0 - 1.0);
			return pow(r, 5.0) * 0.7 + pow(r2, 7.0) * 0.35;
		}

		float fbm(vec2 x) {
			float s = 0.0, a = 0.5;
			for (int i = 0; i < 5; i++) { s += a * vnoise(x); x = x * 2.03 + vec2(17.1, 9.2); a *= 0.5; }
			return s;
		}

		vec3 viewDir(ivec2 p) {
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
			vec4 a = pc.invViewProj * vec4(ndc, 1.0, 1.0);
			vec4 b = pc.invViewProj * vec4(ndc, 0.5, 1.0);
			return normalize(b.xyz / b.w - a.xyz / a.w);
		}

		float dayLevel() { return smoothstep(-0.12, 0.2, pc.sunDir.y); }
		float sunsetLevel() { return smoothstep(-0.18, 0.0, pc.sunDir.y) * (1.0 - smoothstep(0.0, 0.32, pc.sunDir.y)); }
		vec3 realSunColor() { return mix(vec3(1.0, 0.52, 0.22), vec3(1.0, 0.96, 0.88), smoothstep(0.05, 0.45, pc.sunDir.y)); }

		vec3 skyGradient(vec3 V) {
			vec3 S = pc.sunDir.xyz;
			float day = dayLevel(), sunset = sunsetLevel();
			vec3 zen = mix(vec3(0.006, 0.010, 0.028), vec3(0.15, 0.35, 0.80), day);
			vec3 hor = mix(vec3(0.03, 0.045, 0.09), vec3(0.66, 0.80, 0.97), day);
			vec2 vh = V.xz / max(length(V.xz), 1e-4), sh = S.xz / max(length(S.xz), 1e-4);
			float toward = pow(max(dot(vh, sh), 0.0), 2.0);
			hor = mix(hor, vec3(1.0, 0.45, 0.16), sunset * (0.25 + 0.75 * toward));
			zen = mix(zen, vec3(0.22, 0.24, 0.48), sunset * 0.35);
			vec3 c = V.y >= 0.0 ? mix(hor, zen, pow(V.y, 0.5)) : hor * mix(1.0, 0.55, clamp(-V.y * 3.0, 0.0, 1.0));
			return mix(vec3(dot(c, LUMA)) * 0.55, c, pc.world.w); // rain: grey and dim
		}

		vec3 skyFull(vec3 V) {
			vec3 S = pc.sunDir.xyz;
			vec3 c = skyGradient(V);
			float day = dayLevel();
			float vis = smoothstep(-0.03, 0.0, V.y) * pc.world.w; // hidden below the horizon and by rain
			vec3 sc = realSunColor();
			float sd = max(dot(V, S), 0.0);
			c += sc * (pow(sd, 500.0) * 0.5 + pow(sd, 10.0) * 0.10) * smoothstep(-0.1, 0.05, S.y) * vis;
			c = mix(c, sc * 1.25, smoothstep(0.99955, 0.99966, dot(V, S)) * vis);          // round sun
			// the moon: a lit sphere with the game's phase, maria and craters, and a soft halo
			vec3 M = -S;
			float md = dot(V, M);
			float rad = 0.032;                                                            // angular radius
			vec3 mt = normalize(cross(M, abs(M.y) > 0.99 ? vec3(1.0, 0.0, 0.0) : vec3(0.0, 1.0, 0.0)));
			vec3 mb = cross(mt, M);
			vec2 uv = vec2(dot(V, mt), dot(V, mb)) / rad;                                // -1..1 on the disc
			float r2 = dot(uv, uv);
			float edge = 1.0 - smoothstep(0.92, 1.0, r2);
			if (md > 0.0 && edge > 0.0) {
				vec3 N = vec3(uv, sqrt(max(1.0 - r2, 0.0)));
				float a = pc.moon.x;
				float lit = smoothstep(-0.04, 0.08, dot(N, vec3(sin(a), 0.0, cos(a))));
				float maria = smoothstep(0.45, 0.75, vnoise(uv * 2.3 + 7.0)) * 0.28;
				float crater = vnoise(uv * 11.0) * 0.12 + vnoise(uv * 29.0) * 0.06;
				vec3 surf = vec3(0.92, 0.94, 1.0) * (1.0 - maria - crater) * (0.55 + 0.45 * N.z);
				vec3 dark = c * 0.85 + vec3(0.010, 0.012, 0.02);                          // earthshine on the unlit part
				c = mix(c, mix(dark, surf * 1.15, lit), edge * vis);
			}
			float full = 0.5 + 0.5 * cos(pc.moon.x);                                       // halo follows how much is lit
			c += vec3(0.55, 0.65, 0.9) * (pow(max(md, 0.0), 900.0) * 0.18 + pow(max(md, 0.0), 60.0) * 0.035) * full * vis * (1.0 - dayLevel());
			float night = (1.0 - day) * (1.0 - day);
			if (night > 0.01 && V.y > 0.0) {
				vec3 q = floor(V * 280.0);
				float h = hash3(q);
				float tw = 0.6 + 0.4 * sin(pc.sky.w * 2.5 + h * 120.0);
				c += vec3(0.9, 0.95, 1.0) * smoothstep(0.9972, 1.0, h) * night * tw * vis * 1.5;
			}
			return c;
		}

		// soft procedural clouds on a plane high above the vanilla cloud layer; rgb colour, a coverage
		vec4 cloudLayer(vec3 V) {
			float camY = pc.sunDir.w;
			const float H = 270.0;
			if (V.y <= 0.015 || camY >= H) return vec4(0.0);
			float t = (H - camY) / V.y;
			vec2 xz = pc.world.xy + V.xz * t + vec2(pc.sky.w * 2.2, pc.sky.w * 0.7);
			vec2 uv = xz * 0.0032;
			float n = fbm(uv);
			float cover = mix(0.47, 0.32, 1.0 - pc.world.w);
			float dens = smoothstep(cover, cover + 0.26, n);
			if (dens <= 0.0) return vec4(0.0);
			vec3 S = pc.sunDir.xyz;
			float n2 = fbm(uv + S.xz * 0.08);
			float lit = 1.0 - smoothstep(cover, cover + 0.3, n2) * 0.55;  // self shadowing towards the sun
			float day = dayLevel(), sunset = sunsetLevel();
			vec3 sc = realSunColor();
			vec3 amb = skyGradient(normalize(vec3(V.x, 0.4, V.z)));
			vec3 col = amb * 0.65 + sc * lit * (0.55 + 0.25 * sunset) * day;
			col = mix(vec3(0.045, 0.05, 0.075), col, max(day, 0.0));
			col += sc * pow(max(dot(V, S), 0.0), 6.0) * 0.35 * day * (1.0 - dens);       // silver lining
			col = mix(vec3(dot(col, LUMA)) * 0.75, col, pc.world.w);
			float fade = exp(-t * 0.0005);
			return vec4(col, dens * fade * 0.95);
		}

		// ---------------------------------------------------------------- LabPBR materials + wet surfaces
		vec3 ggx(vec3 N, vec3 V, vec3 L, float a, vec3 F0) {
			vec3 H = normalize(V + L);
			float nl = max(dot(N, L), 0.0), nv = max(dot(N, V), 1e-3), nh = max(dot(N, H), 0.0), vh = max(dot(V, H), 0.0);
			float a2 = a * a;
			float d = nh * nh * (a2 - 1.0) + 1.0;
			float D = a2 / (3.14159 * d * d);
			float kk = a * 0.5;
			float G = nl / (nl * (1.0 - kk) + kk) * nv / (nv * (1.0 - kk) + kk);
			vec3 F = F0 + (1.0 - F0) * pow(1.0 - vh, 5.0);
			return min(D * G * F / (4.0 * nv), vec3(6.0));
		}

		// the face under this pixel, found by tracing the camera ray into the RT geometry: its material word, or 0
		uint pbrFace(vec3 P, vec3 n0, out vec2 st) {
			st = vec2(0.0);
			if (pc.moon.y < 0.5) return 0u;
			float dist = length(P);
			vec3 dir = P / max(dist, 1e-4);
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0x01, pc.cam.xyz, 0.0, dir, dist + 0.1);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) return 0u;
			float t = rayQueryGetIntersectionTEXT(q, true);
			if (abs(t - dist) > 0.05 + dist * 0.003) return 0u; // a smaller block (torch, slab, plant) is what we see
			uvec2 a = mt.addr[rayQueryGetIntersectionInstanceCustomIndexEXT(q, true)];
			if (a == uvec2(0u)) return 0u;
			uint m = FaceMats(a).m[(rayQueryGetIntersectionPrimitiveIndexEXT(q, true) >> 1) * 3];
			if ((m & 0x80000000u) == 0u) return 0u;
			vec3 h = pc.cam.xyz + dir * t;
			vec3 lp = h - floor(h - n0 * 0.01);           // 0..1 inside the block behind the face
			vec3 an = abs(n0);
			st = an.x > 0.5 ? lp.zy : an.y > 0.5 ? lp.xz : lp.xy;
			return m;
		}

		vec3 pbrShade(vec3 result, vec3 albedo, vec3 P, vec3 rel, vec3 n0, float sunDirect, float cave,
				float hand, vec3 handCol, float blockLit, vec3 blockTint, vec3 blockDir) {
			float wet = pc.moon.w * (1.0 - cave) * smoothstep(-0.2, 0.8, n0.y);
			vec2 st;
			uint m = pbrFace(P, n0, st);
			if (m == 0u && wet < 0.01) return result;

			vec3 V = -normalize(P);
			vec3 N = n0;
			float smoothness = 0.0, f0 = 0.04, matAO = 1.0, emission = 0.0, porosity = 0.0;
			bool metal = false;
			if (m != 0u) {
				int layer = int(m & 0xFFFu);
				uint op = (m >> 12) & 7u;
				vec2 ab = (op & 1u) != 0u ? st.yx : st;
				if ((op & 2u) != 0u) ab.x = 1.0 - ab.x;
				if ((op & 4u) != 0u) ab.y = 1.0 - ab.y;
				int res = int(pc.moon.z);
				ivec3 tc = ivec3(clamp(ivec2(ab * float(res)), ivec2(0), ivec2(res - 1)), layer);
				vec4 nm = imageLoad(pbrN, tc);
				vec4 sp = imageLoad(pbrS, tc);
				// world directions of +u and +v on this face
				vec3 an = abs(n0);
				vec3 sAx = an.x > 0.5 ? vec3(0, 0, 1) : vec3(1, 0, 0);
				vec3 tAx = an.y > 0.5 ? vec3(0, 0, 1) : vec3(0, 1, 0);
				vec3 dU = ((op & 1u) != 0u ? tAx : sAx) * ((op & 2u) != 0u ? -1.0 : 1.0);
				vec3 dV = ((op & 1u) != 0u ? sAx : tAx) * ((op & 4u) != 0u ? -1.0 : 1.0);
				vec2 nxy = nm.rg * 2.0 - 1.0;
				vec3 nt = vec3(nxy, sqrt(max(1.0 - dot(nxy, nxy), 0.0)));
				N = normalize(dU * nt.x + dV * nt.y + n0 * nt.z); // LabPBR: DirectX-style (+green = +v)
				matAO = nm.b;
				smoothness = sp.r;
				metal = sp.g > 0.898;
				f0 = metal ? 0.0 : max(sp.g, 0.02);
				porosity = sp.b < 0.251 ? sp.b * 4.0 : 0.0;
				emission = sp.a < 0.999 ? sp.a : 0.0;
				// normal map shading: bumps catch the light on one side and fall into shade on the other
				vec3 L = pc.light.xyz;
				float flatL = max(dot(n0, L), 0.0) + 0.15, bump = max(dot(N, L), 0.0) + 0.15;
				result *= mix(1.0, clamp(bump / flatL, 0.5, 1.5), clamp(sunDirect * 1.5, 0.0, 1.0) * 0.8);
				if (blockLit > 0.0) {
					float bf = (max(dot(N, blockDir), 0.0) + 0.3) / (max(dot(n0, blockDir), 0.0) + 0.3);
					result *= mix(1.0, clamp(bf, 0.6, 1.4), clamp(blockLit * 1.5, 0.0, 1.0) * 0.6);
				}
				result *= mix(1.0, matAO, 0.5);
			}
			// rain: porous surfaces darken, every open surface gets a thin glossy water film
			if (wet > 0.0) {
				result *= 1.0 - wet * (0.15 + 0.35 * porosity);
				smoothness = mix(smoothness, max(smoothness, 0.92), wet);
				f0 = max(f0, 0.02);
				N = normalize(mix(N, n0, wet * 0.7));
			}
			float rough = max((1.0 - smoothness) * (1.0 - smoothness), 0.03);
			vec3 F0 = metal ? albedo : vec3(f0);
			vec3 spec = vec3(0.0);
			if (sunDirect > 0.0) spec += ggx(N, V, pc.light.xyz, rough, F0) * sunColor() * sunDirect * (pc.extra2.x > 0.5 ? 2.2 : 0.4);
			if (hand > 0.0) spec += ggx(N, V, normalize(vec3(0.0, -0.3, 0.0) - P), rough, F0) * handCol * hand * 1.6;
			if (blockLit > 0.0) spec += ggx(N, V, blockDir, rough, F0) * blockTint * blockLit * 1.4;
			result += spec * (0.25 + 0.75 * smoothness);
			// smooth surfaces mirror the sky (dimmed in caves; metals tint it with their colour)
			if (smoothness > 0.3) {
				vec3 R = reflect(-V, N);
				vec3 sk = skyGradient(normalize(vec3(R.x, max(R.y, 0.02), R.z))) * (R.y > 0.0 ? 1.0 : 0.5);
				float nv = max(dot(N, V), 0.0);
				vec3 fr = F0 + (1.0 - F0) * pow(1.0 - nv, 5.0);
				float amount = smoothstep(0.3, 1.0, smoothness) * (1.0 - cave);
				result = mix(result, sk * (metal ? albedo * 1.5 : vec3(1.0)), clamp(fr * amount, 0.0, 0.85));
			}
			if (emission > 0.0) result += albedo * emission * 1.4;
			return result;
		}

		vec3 customSky(ivec2 p) {
			vec3 V = viewDir(p);
			vec4 cl = cloudLayer(V);
			return mix(skyFull(V), cl.rgb, cl.a);
		}

		// Directional waves whose wavelengths divide 16 blocks, so the pattern stays put when the TLAS origin
		// (a section corner) moves. Returns the surface normal.
		vec3 waveNormal(vec2 x, float t) {
			const vec3 W[6] = vec3[](vec3(3, 1, 1.1), vec3(-2, 5, 0.8), vec3(7, -3, 1.7),
				vec3(-9, -11, 2.3), vec3(13, 6, 2.9), vec3(-17, 4, 3.4));
			vec2 g = vec2(0.0);
			for (int i = 0; i < 6; i++) {
				vec2 k = W[i].xy * (6.2831853 / 16.0);
				float slope = 0.055 / (1.0 + float(i) * 0.35); // gentle ripples: reflections stay mirror-like
				g += normalize(k) * cos(dot(k, x) + W[i].z * t) * slope;
			}
			return normalize(vec3(-g.x, 1.0, -g.y));
		}

		vec3 skyReflection(vec3 d) {
			if (pc.extra2.y > 0.5) {
				vec4 cl = cloudLayer(d);
				return mix(skyFull(d), cl.rgb, cl.a);
			}
			vec3 s = pc.sky.rgb;
			vec3 horizon = mix(s, vec3(0.85, 0.9, 1.0), 0.45);
			return mix(horizon, s, smoothstep(0.0, 0.45, d.y));
		}

		// Camera under water: light fades with depth, the view fades into dark green-teal water, and sunlight
		// coming through the waves forms ray traced shafts (each step checks if the sun reaches it through the
		// blocks above). Night vision and conduit power keep it bright, as in vanilla.
		float gSunShadow = 0.0; // the shaded pixel's sun shadow (0 lit, 1 shadowed), set by main before underwater()
		vec3 underwater(vec3 c, vec3 P, bool skyPix, ivec2 p) {
			float nv = pc.uw.z;
			float surf = pc.uw.y;
			float camY = pc.sunDir.w;
			float camDepth = max(surf - camY, 0.0);
			float dist = skyPix ? 72.0 : length(P);
			vec3 V = skyPix ? viewDir(p) : P / max(dist, 1e-3);
			float day = clamp(dot(pc.sky.rgb, vec3(0.3, 0.5, 0.2)) * 1.3, 0.06, 1.0);
			float pointY = camY + V.y * dist;
			float lightAt = mix(exp(-0.03 * max(surf - pointY, 0.0)), 1.0, nv);
			vec3 ext = vec3(0.22, 0.065, 0.06) * mix(1.0, 0.45, nv);
			vec3 T = exp(-ext * dist);
			vec3 fogCol = RT_UNDERWATER_FOG * day * mix(exp(-0.04 * camDepth), 1.0, nv) * mix(1.0, 1.6, nv);
			if (!skyPix && pc.params.x > 0.0 && pc.light.y > 0.05) {
				// caustics on the sunlit floor and walls around the camera, only in shallow water (by about 2.5 blocks
				// under the surface they are gone) and never inside a shadow
				float below = max(surf - pointY, 0.0);
				vec2 cx = pc.world.xy + (V * dist).xz + pc.light.xz / pc.light.y * below;
				float fadeC = (1.0 - smoothstep(0.4, 2.5, below)) * smoothstep(48.0, 8.0, dist) * (1.0 - gSunShadow) * 0.5;
				// the water surface seen from below (it writes depth there) is not a floor: no caustic lines on it
				fadeC *= smoothstep(0.05, 0.3, below);
				c *= 1.0 + caustic(cx, pc.sky.w) * 1.8 * fadeC * pc.params.x * RT_CAUSTICS;
			}
			vec3 res = c * lightAt * T + fogCol * (1.0 - T);

			// normally traced at quarter resolution in the shafts pass and blurred in the composite (per pixel here
			// the step jitter showed as dots, more the deeper the camera); negative steps: no composite, trace here
			int STEPS = int(-pc.quality.y);
			if (STEPS > 0 && pc.light.y > 0.05 && pc.params.x > 0.0) {
				float maxT = min(dist, 40.0);
				// interleaved gradient noise instead of white noise: a fine even dither, not random specks
				float jit = ign(vec2(p) + vec2(3.0, 11.0));
				float acc = 0.0;
				for (int i = 0; i < STEPS; i++) {
					float tt = (float(i) + jit) / float(STEPS) * maxT;
					vec3 x = V * tt;
					float wy = camY + x.y;
					if (wy > surf) break;
					float toSurf = (surf - wy) / pc.light.y;
					vec3 xr = x + pc.cam.xyz;
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsOpaqueEXT, 0x01, xr, 0.02, pc.light.xyz, toSurf);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT) continue;
					vec2 exitXZ = pc.world.xy + x.xz + pc.light.xz * toSurf;
					float shaft = smoothstep(0.3, 0.85, vnoise(exitXZ * 0.42 + vec2(pc.sky.w * 0.21, pc.sky.w * 0.13)));
					acc += shaft * exp(-0.09 * tt - 0.035 * toSurf);
				}
				acc *= maxT / float(STEPS);
				float phase = 0.35 + 1.8 * pow(max(dot(V, pc.light.xyz), 0.0), 4.0);
				res += sunColor() * vec3(0.6, 0.95, 0.9) * acc * phase * 0.13 * pc.params.x;
			}
			return res;
		}

		// The game drew translucent layers over the colour b and got f; b is now lit as c. Blending is linear, so the
		// layer's own colour stays as it was and only the share of b that shines through changes.
		vec3 addLayer(vec3 c, vec3 b, ivec2 p) {
			vec3 f = texelFetch(frontColorTex, p, 0).rgb;
			return max(f + (c - b) * (1.0 - layerAlpha(b, f)), 0.0);
		}

		// The colour a mirrored ray finds on screen at pixel sp, with the sun and shadow the RT pass gives that place
		// (the picture itself still has the game's flat light at this point).
		vec3 screenColour(ivec2 sp, vec3 n) {
			float s = 0.0, w = 0.0;
			for (int i = 0; i < 5; i++) {
				ivec2 q = clamp(sp + ivec2(i == 1 ? 2 : i == 2 ? -2 : 0, i == 3 ? 2 : i == 4 ? -2 : 0), ivec2(0), pc.info.xy - 1);
				vec4 m = imageLoad(maskImg, q);
				if (i > 0 && dot(octDecode(m.ba), n) < 0.9) continue;
				s += m.r * m.g;
				w += 1.0;
			}
			s /= w;
			float lit = pc.params.w * imageLoad(maskImg, sp).g * (1.0 - s) * clamp(dot(n, pc.light.xyz) * 1.5, 0.0, 1.0);
			return texelFetch(colorTex, sp, 0).rgb * mix(vec3(1.0), mix(vec3(1.0), sunColor() * 1.12, 0.75), lit) * mix(vec3(1.0), RT_SHADOW_TINT, s);
		}

		// What a mirrored ray sees on a block. P0, o: its start relative to the camera and to the TLAS origin, t: how far
		// it flew, trav: the way from the eye to the mirror, inst, prim: what it hit. Taken from the screen where the spot
		// is visible there, else made up from the block's texture, the sun (with a shadow ray) and the lamps around.
		vec3 blockReflect(vec3 P0, vec3 o, vec3 Rd, float t, float trav, int inst, int prim) {
			vec3 hp = P0 + Rd * t, h = o + Rd * t;
			vec3 n = -Rd, albedo = vec3(0.42, 0.40, 0.36);
			float emit = 0.0;
			uvec2 a = mt.addr[inst];
			if (a != uvec2(0u)) {
				int f = (prim >> 1) * 3;
				uint m = FaceMats(a).m[f], sw = FaceMats(a).m[f + 1], tw = FaceMats(a).m[f + 2];
				uint fd = (m >> 16) & 7u;
				if (fd > 0u) {
					int ax = int(fd - 1u) >> 1;
					n = vec3(0.0);
					n[ax] = Rd[ax] > 0.0 ? -1.0 : 1.0;
				}
				if (sw != 0u) {
					vec3 an = abs(n);
					vec3 lp = fract(h - n * 0.01);
					// the way block models lay their textures on each side
					vec2 st = an.y > 0.5 ? vec2(lp.x, n.y > 0.0 ? lp.z : 1.0 - lp.z)
						: an.x > 0.5 ? vec2(n.x > 0.0 ? 1.0 - lp.z : lp.z, 1.0 - lp.y) : vec2(n.z > 0.0 ? lp.x : 1.0 - lp.x, 1.0 - lp.y);
					int lg = int(sw >> 28), size = 1 << lg;
					ivec2 at = ivec2(int(sw & 0x3FFFu), int((sw >> 14) & 0x3FFFu)) + clamp(ivec2(st * float(size)), ivec2(0), ivec2(size - 1));
					int top = min(textureQueryLevels(blockAtlas) - 1, lg);
					float perPixel = float(size) * (trav + t) / (float(pc.info.y) * 0.75 * max(abs(dot(Rd, n)), 0.15));
					int lod = clamp(int(log2(max(perPixel, 1.0)) + 0.5), 0, top);
					vec4 tx = texelFetch(blockAtlas, at >> lod, lod);
					if (tx.a < 0.5) tx = texelFetch(blockAtlas, at >> top, top);
					if (tx.a > 0.05) albedo = tx.rgb * vec3(float((tw >> 16) & 255u), float((tw >> 8) & 255u), float(tw & 255u)) / 255.0;
				}
				emit = float((tw >> 24) & 15u) / 15.0;
			}
			vec4 clip = inverse(pc.invViewProj) * vec4(hp, 1.0);
			if (clip.w > 0.0) {
				vec3 ndc = clip.xyz / clip.w;
				if (all(lessThan(abs(ndc.xy), vec2(1.0)))) {
					ivec2 sp = ivec2((ndc.xy * 0.5 + 0.5) * vec2(pc.info.xy));
					float sd = texelFetch(depthTex, sp, 0).r;
					// the same spot and the same side of the block, not its back seen in the mirror
					if (abs(sd - ndc.z) <= 0.025 * max(ndc.z, 1e-5) && dot(octDecode(imageLoad(maskImg, sp).ba), n) > 0.3) return screenColour(sp, n);
				}
			}
			float day = dayLevel(), nv = pc.uw.z;
			float open = 1.0 - enclosure(h + n * 0.5);
			float bounce = 0.0;
			if (n.y < -0.5) {
				// the underside of a pier or a bridge has no sky above it, but daylight comes in from the sides and off
				// the water or ground below
				float sides = 0.0;
				for (int i = 0; i < 8; i++) {
					float an = float(i) * 0.7854 + 0.39;
					rayQueryEXT q;
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, h + n * 0.3, 0.0, vec3(cos(an), 0.0, sin(an)), 24.0);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) sides += 0.125;
				}
				open = max(open, sides * 0.9);
				bounce = sides * day;
			}
			float side = n.y > 0.5 ? 1.0 : n.y < -0.5 ? 0.5 : abs(n.x) > 0.5 ? 0.65 : 0.82; // the game's fixed side shading
			vec3 skyL = vec3(mix(0.2, 1.0, open) * mix(0.16, 1.0, day));
			float nl = dot(n, pc.light.xyz);
			float sun = 0.0;
			if (nl > 0.0 && open > 0.02 && pc.params.x > 0.01) {
				rayQueryEXT q;
				rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, h + n * 0.02, 0.0, pc.light.xyz, 160.0);
				while (rayQueryProceedEXT(q)) {}
				if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT && !entBlocked(h + n * 0.02, pc.light.xyz, 0.03, 48.0, true))
					sun = clamp(nl * 1.5, 0.0, 1.0);
			}
			skyL *= mix(mix(vec3(1.0), RT_SHADOW_TINT, pc.params.x), mix(vec3(1.0), sunColor() * 1.12, 0.75), sun);
			vec3 light = max(skyL, vec3(max(0.03, 0.8 * nv))) * side;
			light = max(light, vec3(0.72, 0.82, 0.90) * bounce);
			if (open * day < 0.8) {
				float shade, reach;
				vec3 tint, ldir;
				blockLights(h + n * 0.02, n, shade, tint, reach, ldir);
				light += tint * clamp(reach * 1.5, 0.0, 1.0) * (1.0 - shade) * (1.0 - 0.6 * open * day) * 0.9;
			}
			return min(albedo * max(light, vec3(emit * 1.15)), vec3(1.2));
		}

		// An entity in the way of a mirrored ray (from P, rel: the same relative to the TLAS origin) that flew t blocks
		// replaces what it saw: the shaded screen colour where the spot is visible, else its texture under the light there.
		void entReflect(vec3 P, vec3 rel, vec3 Rd, float t, inout vec3 refl) {
			int prim;
			vec4 tex;
			float te = entHit(rel, Rd, 0.0, min(t, 64.0), true, prim, tex);
			if (te < 0.0) return;
			vec3 hp = P + Rd * te;
			vec4 clip = inverse(pc.invViewProj) * vec4(hp, 1.0);
			if (clip.w > 0.0) {
				vec3 ndc = clip.xyz / clip.w;
				if (all(lessThan(abs(ndc.xy), vec2(1.0)))) {
					ivec2 sp = ivec2((ndc.xy * 0.5 + 0.5) * vec2(pc.info.xy));
					float sd = texelFetch(depthTex, sp, 0).r;
					vec3 sn = entNormal(prim);
					if (dot(sn, Rd) > 0.0) sn = -sn;
					if ((eq.e[(prim >> 1) * 8 + 7] & 2u) == 0u && abs(sd - ndc.z) <= 0.01 * max(ndc.z, 1e-5)
						&& dot(octDecode(imageLoad(maskImg, sp).ba), sn) > 0.3) { refl = screenColour(sp, sn); return; }
				}
			}
			int b = (prim >> 1) * 8;
			uint tint = eq.e[b + 4], li = eq.e[b + 5];
			vec3 c = tex.rgb * vec3(float((tint >> 16) & 255u), float((tint >> 8) & 255u), float(tint & 255u)) / 255.0;
			vec3 n = entNormal(prim);
			if (dot(n, Rd) > 0.0) n = -n;
			float block = float(li & 15u) / 15.0, sky = float((li >> 8) & 15u) / 15.0;
			float l = max(max(block * block, sky * sky * mix(0.16, 0.85, dayLevel())), max(0.04, 0.7 * pc.uw.z));
			vec3 lit = vec3(l * (0.72 + 0.28 * n.y));
			float nl = dot(n, pc.light.xyz);
			if (nl > 0.0 && sky > 0.5 && pc.params.x > 0.01) {
				vec3 o = hp + pc.cam.xyz + n * 0.02;
				rayQueryEXT q;
				rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, o, 0.0, pc.light.xyz, 160.0);
				while (rayQueryProceedEXT(q)) {}
				if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT && !entBlocked(o, pc.light.xyz, 0.03, 32.0, true))
					lit += sunColor() * nl * 0.45 * pc.params.x;
			}
			refl = c * lit;
		}

		// Reflections on glass blocks and panes (clear, stained, modded): the pane's outer face mirrors the traced world or
		// the sky, faintly from straight on and clearly at low angles. front: distance to the nearest drawn surface.
		vec3 glassReflect(vec3 c, ivec2 p, float front) {
			vec3 V = viewDir(p);
			vec3 eye = posAt(p, 1.0); // with view bobbing the eye is not exactly at the camera position
			rayQueryEXT g;
			rayQueryInitializeEXT(g, tlas, gl_RayFlagsOpaqueEXT, 0x02, pc.cam.xyz + eye, 0.0, V, min(front + 0.05, 96.0));
			while (rayQueryProceedEXT(g)) {}
			if (rayQueryGetIntersectionTypeEXT(g, true) == gl_RayQueryCommittedIntersectionNoneEXT) return c;
			uvec2 a = mt.addr[rayQueryGetIntersectionInstanceCustomIndexEXT(g, true)];
			if (a == uvec2(0u)) return c;
			uint word = FaceMats(a).m[rayQueryGetIntersectionPrimitiveIndexEXT(g, true) >> 1];
			uint fd = (word >> 25) & 7u;
			bool ice = (word & (1u << 28)) != 0u;
			if (fd == 0u) return c;
			float tg = rayQueryGetIntersectionTEXT(g, true);
			int ax = int(fd - 1u) >> 1;
			vec3 N = vec3(0.0);
			N[ax] = V[ax] > 0.0 ? -1.0 : 1.0;
			float cosT = abs(V[ax]);
			vec3 P = eye + V * tg;
			vec3 Rd = reflect(V, N);
			float F = 0.07 + 0.75 * pow(1.0 - cosT, 4.0);
			if (ice) {
				// frozen water: nearly as much of a mirror, slightly uneven, and pale instead of blue
				F = 0.20 + 0.70 * pow(1.0 - cosT, 3.0);
				vec3 w = P + vec3(pc.world.x, pc.sunDir.w, pc.world.y);
				vec2 s = ax == 1 ? w.xz : ax == 0 ? w.zy : w.xy;
				vec3 r = (vec3(vnoise(s * 1.3), vnoise(s * 1.3 + 17.0), vnoise(s * 1.3 + 41.0)) - 0.5) * 0.05;
				r[ax] = 0.0;
				Rd = normalize(Rd + r);
				if (dot(Rd, N) < 0.01) Rd = normalize(Rd + N * (0.01 - dot(Rd, N)));
				c = mix(c, vec3(dot(c, LUMA)) * vec3(0.95, 1.0, 1.04), 0.85);
			}
			F *= 1.0 - smoothstep(64.0, 96.0, tg);
			float nvDark = pc.uw.z * (1.0 - dayLevel());
			vec3 rel = P + pc.cam.xyz + N * 0.02;
			vec3 refl;
			float tw = 96.0;
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0x01, rel, 0.0, Rd, 96.0);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
				// the mirrored sun is a glint, not a second sun
				refl = min(skyReflection(normalize(vec3(Rd.x, max(Rd.y, 0.02), Rd.z))), vec3(1.2));
				refl = mix(refl, NV_SEA * 1.2, 0.8 * nvDark);
			} else {
				tw = rayQueryGetIntersectionTEXT(q, true);
				refl = blockReflect(P, rel, Rd, tw, tg, rayQueryGetIntersectionInstanceCustomIndexEXT(q, true), rayQueryGetIntersectionPrimitiveIndexEXT(q, true));
			}
			if (ice) refl = mix(refl, vec3(dot(refl, LUMA)) * vec3(0.95, 1.0, 1.05), 0.6); // the sky in it is pale too
			entReflect(P, rel, Rd, tw, refl);
			return mix(c, refl, F);
		}

		// P: water surface point, Pb: the bottom seen through it (both camera-relative)
		vec3 waterShade(ivec2 p, vec3 shadedBottom, vec3 P, vec3 rel, vec3 Pb, float shadow, float k) {
			vec3 V = normalize(P);
			float dist = length(P);
			// calm the waves with distance: fewer sparkles that alias into noise
			vec3 N = normalize(mix(vec3(0.0, 1.0, 0.0), waveNormal(rel.xz, pc.sky.w), 1.0 / (1.0 + dist * 0.025)));
			vec3 Rd = reflect(V, N);
			if (Rd.y < 0.02) Rd = normalize(vec3(Rd.x, 0.02, Rd.z));
			float cosT = clamp(dot(-V, N), 0.0, 1.0);
			// glassy water reflects a little even when looked at from above
			// stylised Fresnel: a clear mirror at low angles, still reflective looking down
			float F = 0.28 + 0.72 * pow(1.0 - cosT, 3.0);
			// night vision after dark: the water is lit as in daylight, and the black sky must not mirror over it
			float nvDark = pc.uw.z * (1.0 - dayLevel());

			// Refraction: gather the bottom from a small disc around the wave-shifted point (the clear_water pack
			// has no texture pattern, so this only softens the bottom a little). Only samples that are also under
			// water are used, so the shore does not bleed in.
			float surf = rel.y;
			float depthV = max(length(Pb) - dist, 0.0);
			vec3 raw = texelFetch(colorTex, p, 0).rgb;
			vec3 shadeMul = shadedBottom / max(raw, vec3(0.02)); // this pixel's shadow/AO shading
			// a shadow seen through water is softer: light scattered in the water fills it, so undo half of it
			shadeMul /= mix(vec3(1.0), RT_SHADOW_TINT, 0.5 * shadow * k);
			vec2 centre = vec2(p) + N.xz * min(depthV, 3.0) * 55.0 / (1.0 + dist * 0.12);
			float radius = clamp(40.0 / (1.0 + dist), 1.5, 4.0);
			vec3 acc = vec3(0.0);
			float accW = 0.0, accD = 0.0;
			for (int i = 0; i < 8; i++) {
				float a = float(i) * 2.39996323;
				vec2 o = vec2(cos(a), sin(a)) * radius * sqrt((float(i) + 0.5) / 8.0);
				ivec2 rp = clamp(ivec2(centre + o), ivec2(0), pc.info.xy - 1);
				if (texelFetch(depthTex, rp, 0).r <= 0.0) continue;
				vec3 Pr = viewPos(rp);
				if (Pr.y + pc.cam.y >= surf - 0.05) continue;
				acc += texelFetch(colorTex, rp, 0).rgb;
				accD += max(length(Pr) - dist, 0.0);
				accW += 1.0;
			}
			vec3 seen = accW > 0.0 ? acc / accW : raw;
			if (accW > 0.0) depthV = accD / accW;
			// remove the water layer the game blended on top
			seen = clamp((seen - WATER_A * WATER_C) / (1.0 - WATER_A), 0.0, 1.0);
			vec3 bottom = seen * shadeMul * vec3(0.84, 0.95, 0.93); // a faint green-teal filter, even in shallow water
			// caustics only on a shallow, sunlit bottom: gone by about 2.5 blocks of water, so deeper water does
			// not show a bright line pattern that reads as painted on the surface
			float colDepth = max(surf - (Pb.y + pc.cam.y), 0.0);
			float shallow = 1.0 - smoothstep(0.4, 2.5, colDepth);
			if (pc.light.y > 0.05 && shallow > 0.0) {
				vec2 cx = pc.world.xy + Pb.xz + pc.light.xz / pc.light.y * colDepth;
				float lit = (1.0 - shadow * k) * pc.params.x;
				bottom *= 1.0 + caustic(cx, pc.sky.w) * 0.9 * lit * shallow * RT_CAUSTICS;
			}
			// absorption: clear near the shore, deep water fades to a dark green-teal (not a saturated blue)
			float day = clamp(dot(pc.sky.rgb, vec3(0.3, 0.5, 0.2)) * 1.3, 0.06, 1.0);
			day = max(day, 0.85 * nvDark);
			// in-scattering: sunlit water is a milky green-teal of its own, not just a filter over the bottom
			float sunlit = max((1.0 - 0.6 * shadow * k) * pc.params.x, 0.8 * nvDark);
			vec3 deep = RT_WATER_DEEP * day + RT_WATER_SUNLIT * sunlit;
			// strong, Minecraft-scaled absorption: 1 block is clearly tinted, 3+ blocks fade to the water's own colour
			vec3 trans = exp(-RT_WATER_ABSORPTION * (depthV + 0.9));
			vec3 base = clamp(bottom, 0.0, 1.0) * trans + deep * (1.0 - trans);

			vec3 refl = skyReflection(Rd);
			float tWater = 160.0;
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0x01, rel + vec3(0.0, 0.03, 0.0), 0.0, Rd, 160.0);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
				float t = rayQueryGetIntersectionTEXT(q, true);
				tWater = t;
				refl = blockReflect(P, rel + vec3(0.0, 0.03, 0.0), Rd, t, dist, rayQueryGetIntersectionInstanceCustomIndexEXT(q, true),
					rayQueryGetIntersectionPrimitiveIndexEXT(q, true));
				refl = mix(refl, skyReflection(Rd), smoothstep(60.0, 160.0, t)); // distant hits fade into the sky
			}
			refl = mix(refl, NV_SEA * 1.2, 0.9 * nvDark);
			entReflect(P, rel + vec3(0.0, 0.03, 0.0), Rd, tWater, refl);
			// water in a shadow (tree, cliff) is darker: less light scattered back out of it
			// (the bottom colour is already shadowed, so only a little more here)
			base *= mix(1.0, 0.92, shadow * k);
			// at night the absorption model alone turns all water black; lean on the game's own moonlit water
			// colour then, which also matches the water beyond the traced radius (no dark edge)
			base = mix(base, shadedBottom, 0.65 * (1.0 - dayLevel()) * (1.0 - pc.uw.z));
			vec3 c = mix(base, refl, F);
			float R = pc.params.y;
			vec2 h = abs(rel.xz - 8.0);
			float edge = 1.0 - smoothstep(R - 24.0, R - 2.0, max(h.x, h.y)); // fade out at the edge of the traced area
			// sun glint on the waves, blocked where the water is in shadow
			float RdL = max(dot(Rd, pc.light.xyz), 0.0);
			// a tight, sparkly glint (looking down at a high sun used to show a big white blob)
			float sun = pow(RdL, 700.0) * 30.0 * (1.0 - shadow);
			// the broad sheen also comes from the bright sky around the sun, so the waves stay visible in the shade of
			// trees, piers and overhangs (only the sharp sun sparkle needs the sun itself)
			sun += (pow(RdL, 90.0) * 0.6 + pow(RdL, 12.0) * 0.03) * mix(1.0, 0.45, shadow);
			c += sun * pc.params.x * sunColor();
			// the waves' own light and dark sides, in sun and shade alike
			vec2 ld = pc.light.xz + vec2(1e-4);
			float tilt = dot(N.xz, normalize(ld)) * 1.6 + dot(N.xz, normalize(-V.xz + vec2(1e-4))) * 0.9;
			c *= 1.0 + clamp(tilt, -0.25, 0.25);
			return mix(mix(shadedBottom, NV_SEA, 0.85 * nvDark), c, edge);
		}

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			ivec2 size = pc.info.xy;
			if (p.x >= size.x || p.y >= size.y) return;

			vec4 col = texelFetch(colorTex, p, 0);
			float d0 = texelFetch(depthTex, p, 0).r;
			// a translucent layer (glass, ice, the water surface from below) in front of the surface lit here
			float dFront = texelFetch(frontDepthTex, p, 0).r;
			bool layered = dFront > d0 * 1.0005 + 1e-9;
			int debug = int(pc.params.z);
			vec4 c = imageLoad(maskImg, p);
			float k = c.g;
			bool skyOn = pc.extra2.y > 0.5 && debug == 0;
			bool under = pc.uw.x > 0.5 && debug == 0;
			if (d0 <= 0.0) {
				vec4 sc = debug != 0 ? vec4(1.0) : (skyOn && !under) ? vec4(rtSky(customSky(p), viewDir(p)), col.a) : col;
				if (debug == 0) {
					if (under && layered && pc.extra2.y > 0.5) sc.rgb = rtSky(customSky(p), viewDir(p)); // the sky above the water
					sc.rgb = addLayer(sc.rgb, col.rgb, p);
				}
				if (under) sc.rgb = underwater(sc.rgb, layered ? posAt(p, dFront) : vec3(0.0), !layered, p);
				else if (debug == 0) sc.rgb = glassReflect(sc.rgb, p, layered ? length(posAt(p, dFront)) : 96.0);
				imageStore(outImg, p, sc);
				return;
			}
			vec3 n0 = octDecode(c.ba);
			vec3 P = viewPos(p);
			vec3 rel = P + pc.cam.xyz;
			if (skyOn) {
				// vanilla's blocky clouds (they write depth): replace them with our sky where no terrain is there
				float wy = P.y + pc.sunDir.w;
				if (wy > 185.0 && wy < 200.0 && length(P.xz) > 6.0) {
					bool terrain = false;
					int R = int(pc.params.y);
					int N = R * 2 + 16;
					ivec2 hc = ivec2(floor(rel.xz)) + R;
					if (pc.info.w != 0 && all(greaterThanEqual(hc, ivec2(0))) && all(lessThan(hc, ivec2(N)))) {
						terrain = float(hm.top[hc.y * N + hc.x]) > rel.y - 2.0;
					}
					if (!terrain) { imageStore(outImg, p, vec4(addLayer(rtSky(customSky(p), viewDir(p)), col.rgb, p), col.a)); return; }
				}
			}
			vec3 Pw;
			bool water = pc.cam.w > 0.5 && findWater(P, rel, Pw);
			if (debug == 4) {
				// blue: water; red: no water column; green: point above the surface; yellow: camera below; magenta: off grid / disabled
				vec3 dc = vec3(1.0, 0.0, 1.0);
				int R = int(pc.params.y);
				int N = R * 2 + 16;
				ivec2 hc = ivec2(floor(rel.xz)) + R;
				if (water) dc = vec3(0.2, 0.5, 1.0);
				else if (pc.info.w != 0 && pc.cam.w > 0.5 && all(greaterThanEqual(hc, ivec2(0))) && all(lessThan(hc, ivec2(N)))) {
					int top = hm.top[N * N + hc.y * N + hc.x];
					if (top < -100000000) dc = vec3(1.0, 0.0, 0.0);
					else if (rel.y > float(top) + 1.05) dc = vec3(0.0, 1.0, 0.0);
					else dc = vec3(1.0, 1.0, 0.0);
				}
				imageStore(outImg, p, vec4(mix(col.rgb, dc, 0.6), 1.0));
				return;
			}
			// joint bilateral blur: same depth (relative, reversed Z ~ 1/z) and same facing only,
			// so penumbrae and AO get smooth while block edges stay sharp
			float sum = 0.0, aoSum = 0.0, wsum = 0.0, giW = 0.0;
			vec3 giSum = vec3(0.0);
			for (int y = -3; y <= 3; y++) {
				for (int x = -3; x <= 3; x++) {
					ivec2 q = p + ivec2(x, y);
					if (q.x < 0 || q.y < 0 || q.x >= size.x || q.y >= size.y) continue;
					float d = texelFetch(depthTex, q, 0).r;
					if (d <= 0.0) continue;
					vec4 mq = imageLoad(maskImg, q);
					float nd = max(dot(octDecode(mq.ba), n0), 0.0);
					float w = exp(-float(x * x + y * y) * 0.12) * exp(-abs(d - d0) / d0 * 25.0) * pow(nd, 16.0);
					vec4 aq = imageLoad(aoImg, q);
					sum += mq.r * w;
					aoSum += aq.r * w;
					giSum += aq.gba * w;
					wsum += w;
				}
			}
			// GI is low frequency: a second, wider ring of taps (stride 3) smooths the 2 rays per pixel
			for (int y = -3; y <= 3; y++) {
				for (int x = -3; x <= 3; x++) {
					if (abs(x) < 2 && abs(y) < 2) continue;
					ivec2 q = p + ivec2(x, y) * 3;
					if (q.x < 0 || q.y < 0 || q.x >= size.x || q.y >= size.y) continue;
					float d = texelFetch(depthTex, q, 0).r;
					if (d <= 0.0) continue;
					vec4 mq = imageLoad(maskImg, q);
					float nd = max(dot(octDecode(mq.ba), n0), 0.0);
					float w = exp(-float(x * x + y * y) * 0.08) * exp(-abs(d - d0) / d0 * 25.0) * pow(nd, 16.0);
					giSum += imageLoad(aoImg, q).gba * w;
					giW += w;
				}
			}
			float shadow = wsum > 1e-4 ? sum / wsum : c.r;
			float ao = wsum > 1e-4 ? aoSum / wsum : imageLoad(aoImg, p).r;

			if (debug == 1) { imageStore(outImg, p, vec4(vec3(1.0 - shadow * k), 1.0)); return; }
			if (debug == 2) { imageStore(outImg, p, vec4(n0 * 0.5 + 0.5, 1.0)); return; }
			if (debug == 3) { imageStore(outImg, p, vec4(vec3(k), 1.0)); return; }
			if (debug == 5) { imageStore(outImg, p, vec4(vec3(ao), 1.0)); return; }
			vec3 gi = (wsum + giW) > 1e-4 ? giSum / (wsum + giW) : imageLoad(aoImg, p).gba;
			if (debug == 6) { imageStore(outImg, p, vec4(gi * 2.0, 1.0)); return; }

			float s = shadow * k;
			// seen from under water, light scattered in the water fills the shadows on the bottom
			if (under && P.y + pc.sunDir.w < pc.uw.y) s *= 0.5;
			gSunShadow = s;
			float ndl = dot(n0, pc.light.xyz);
			// shadow: darker and bluish (only sky light remains); sunlight: warm, golden when the sun is low
			vec3 shadowTint = RT_SHADOW_TINT;
			vec3 litTint = mix(vec3(1.0), sunColor() * 1.12, 0.75);
			float warm = pc.params.w * k * (1.0 - shadow) * clamp(ndl * 1.5, 0.0, 1.0);
			vec3 mul = mix(vec3(1.0), litTint, warm) * mix(vec3(1.0), shadowTint, s);
			// AO darkens a bit less in direct sunlight
			mul *= mix(1.0, ao, pc.extra.x * (1.0 - 0.4 * warm));
			vec3 result = col.rgb * mul;
			// sunlight coloured by stained glass, and sun patches indoors (through windows and openings);
			// a small depth-aware blur hides the 2-ray noise of the indoor term
			vec4 gs = imageLoad(glassImg, p);
			{
				float aSum = gs.a, wS = 1.0;
				vec3 cSum = gs.rgb;
				// 7x7 taps, 2 pixels apart, on the same surface (depth and normal): the 2-ray sun noise and the
				// jittered glass colour average into a smooth patch instead of speckles
				for (int y = -3; y <= 3; y++) {
					for (int x = -3; x <= 3; x++) {
						if (x == 0 && y == 0) continue;
						ivec2 q = p + ivec2(x, y) * 2;
						if (q.x < 0 || q.y < 0 || q.x >= size.x || q.y >= size.y) continue;
						float dq = texelFetch(depthTex, q, 0).r;
						if (abs(dq - d0) > d0 * 0.02) continue;
						if (dot(octDecode(imageLoad(maskImg, q).ba), n0) < 0.9) continue;
						float w = exp(-float(x * x + y * y) * 0.12);
						vec4 gq = imageLoad(glassImg, q);
						aSum += gq.a * w;
						cSum += gq.rgb * w;
						wS += w;
					}
				}
				gs.a = aSum / wS;
				gs.rgb = cSum / wS;
			}
			float sunDirectAll = k * (1.0 - shadow) * clamp(ndl * 1.5, 0.0, 1.0);
			result *= mix(vec3(1.0), gs.rgb, sunDirectAll);
			// only where the game's light left the surface dark (a lit overhang or shore is bright already; a soft
			// threshold, so the light and dark grains of one texture do not turn into speckles),
			// and never under water (the water pass shades the bottom itself)
			float inSun = water ? 0.0 : gs.a * clamp(ndl * 1.5, 0.0, 1.0) * (1.0 - smoothstep(0.3, 0.6, dot(col.rgb, LUMA)));
			if (debug == 0 && inSun > 0.0) result += col.rgb * sunColor() * gs.rgb * inSun * RT_INDOOR_SUN;
			// bounced sunlight: strongest where direct sun is missing, tinted by what it bounced off
			float direct = k * (1.0 - shadow) * clamp(ndl * 1.5, 0.0, 1.0); // how much sun this pixel gets itself
			result += col.rgb * gi * pc.uw.w * (1.6 - 1.2 * direct) * mix(1.0, ao, 0.5);

			// torches & co: ray traced shadows and coloured light where the sun does not reach (indoors, caves, night)
			{
				float tShade, tW;
				vec3 tTint, tDir;
				blockLights(rel + n0 * 0.02, n0, tShade, tTint, tW, tDir);
				float bw = clamp(tW * 1.5, 0.0, 1.0) * (1.0 - k);
				float nv = pc.uw.z;
				// light held in the hand: a point light just below the camera, with a ray traced shadow
				float hand = 0.0;
				vec3 handCol = vec3(1.0);
				if (pc.quality.z > 0.5 && debug == 0) {
					vec3 L = vec3(0.0, -0.3, 0.0);
					vec3 dv = L - P;
					float dist = length(dv);
					float reach = pc.quality.z * 0.9;
					if (dist < reach) {
						vec3 ld = dv / max(dist, 1e-3);
						float w = 1.0 - dist / reach;
						w = w * w * (0.3 + 0.7 * max(dot(n0, ld), 0.0));
						if (w > 0.005 && dist > 0.9) {
							rayQueryEXT q;
							rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, rel + n0 * 0.03, 0.0, ld, dist - 0.8);
							while (rayQueryProceedEXT(q)) {}
							if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT
								|| entBlocked(rel + n0 * 0.02, ld, 0.03, dist - 0.8, false)) w = 0.0;
						}
						hand = w;
						uint hc = floatBitsToUint(pc.quality.w);
						handCol = vec3(float(hc & 255u), float((hc >> 8) & 255u), float((hc >> 16) & 255u)) / 255.0;
					}
				}
				if (debug == 0) {
					// caves and roofed rooms: without sky access and away from lights they sink into real darkness
					float cave = water ? 0.0 : enclosure(rel + n0 * 0.5);
					float litHere = bw * (1.0 - tShade);
					// at night the outside is dark as well: roofed places then only differ a little
					float dayF = pc.extra2.x * smoothstep(0.0, 0.2, pc.light.y);
					float dark = cave * (1.0 - clamp(litHere * 1.6 + hand * 2.0 + inSun * 3.0, 0.0, 1.0)) * (1.0 - nv) * RT_CAVE_DARKNESS * mix(0.3, 1.0, dayF);
					result *= 1.0 - dark;
					if (bw > 0.0) {
						// coloured light: saturated near the source, and a warm glow added on top
						result *= mix(vec3(1.0), tTint * 1.2, 0.75 * litHere);
						result += col.rgb * tTint * litHere * litHere * 0.55 * RT_BLOCK_LIGHT * (1.0 - 0.5 * nv);
						result *= mix(1.0, 0.32, tShade * bw * pc.extra2.w * (1.0 - 0.75 * nv));
					}
					if (hand > 0.0) {
						result *= mix(vec3(1.0), handCol * 1.2, 0.6 * hand);
						result += col.rgb * handCol * hand * 0.9 * RT_BLOCK_LIGHT;
					}
					if (!water) {
						float sunDirect = k * (1.0 - shadow) * max(ndl, 0.0) + inSun;
						result = pbrShade(result, col.rgb, P, rel, n0, sunDirect, cave, hand, handCol, litHere, tTint, tDir);
					}
				}
			}
			if (debug == 0) result = rtSurface(result, P, n0, s, ao, gi);
			float nvFar = pc.uw.z * (1.0 - dayLevel());
			if (nvFar > 0.0 && pc.cam.w > 0.5 && !under && !water && !mapped(rel)) {
				// night vision after dark: the game's far water is bright violet; give it the colour of ours. Told by the
				// sea level or the water at the area's edge (an island there says nothing about the sea behind it)
				int N = int(pc.params.y) * 2 + 16;
				vec3 Pf;
				if (abs(P.y + pc.cam.y - float(hm.top[3 * N * N]) - 0.889) < 0.06
						|| (farWater(P - vec3(0.0, 0.3, 0.0), Pf) && abs(Pf.y - P.y) < 0.06))
					result = mix(result, NV_SEA, 0.85 * nvFar);
			}
			if (water) result = rtWater(waterShade(p, result, Pw, Pw + pc.cam.xyz, P, shadow, k), Pw);

			// light scattered towards the camera around the sun: distant terrain glows warm at sunrise and sunset
			vec3 Pv = water ? Pw : P;
			float dist = length(Pv);
			float VdL = max(dot(Pv / max(dist, 1e-3), pc.light.xyz), 0.0);
			float glow = (1.0 - exp(-dist / 140.0)) * (pow(VdL, 5.0) * 0.45 + 0.02) * pc.params.x * pc.extra.w * pc.extra2.x;
			result = mix(result, sunColor() * mix(0.9, 1.0, pc.light.y), clamp(glow, 0.0, 0.6));
			if (under) {
				if (layered) {
					result = addLayer(result, col.rgb, p);
					P = posAt(p, dFront); // the water between the camera and the glass or the surface, not beyond it
				}
				imageStore(outImg, p, vec4(underwater(result, P, false, p), col.a));
				return;
			}
			if (skyOn) {
				// aerial perspective: the air between the camera and far terrain scatters sky light, so distant
				// hills turn into a pale, bright haze (the soft depth of path-traced renders)
				vec3 hazeDir = normalize(vec3(Pv.x, max(Pv.y, 0.0) * 0.3 + 0.05 * dist, Pv.z));
				float haze = (1.0 - exp(-dist * 0.0032)) * RT_HAZE * (0.35 + 0.65 * pc.params.x);
				result = mix(result, skyGradient(hazeDir) * 1.04, clamp(haze, 0.0, 0.7));
				// blend the far terrain into our horizon instead of vanilla's fog colour
				float fogF = smoothstep(pc.world.z * 0.55, pc.world.z * 0.98, length(Pv.xz));
				result = mix(result, skyGradient(normalize(vec3(Pv.x, max(Pv.y, 0.0) * 0.15, Pv.z))), fogF * 0.9);
			}
			if (layered) result = addLayer(result, col.rgb, p);
			if (debug == 0) result = glassReflect(result, p, layered ? length(posAt(p, dFront)) : dist);
			imageStore(outImg, p, vec4(result, col.a));
		}
		""";

	/** Bloom, step 1: quarter-resolution bright pass with a soft knee. */
	private static final String BLOOM_DOWN = COMMON + """
		void main() {
			ivec2 q = ivec2(gl_GlobalInvocationID.xy);
			ivec2 bs = (pc.info.xy + 3) / 4;
			if (q.x >= bs.x || q.y >= bs.y) return;
			vec3 s = vec3(0.0);
			for (int y = 0; y < 4; y++) {
				for (int x = 0; x < 4; x++) {
					vec3 c = imageLoad(outImg, min(q * 4 + ivec2(x, y), pc.info.xy - 1)).rgb;
					s += c * smoothstep(0.88, 1.0, dot(c, LUMA)); // the sun, glints and white blocks; not the sky
				}
			}
			imageStore(bloomA, q, vec4(s / 16.0, 1.0));
		}
		""";

	/** Bloom, step 2: separable Gaussian blur at quarter resolution (A -> B horizontally, B -> A vertically). */
	private static String bloomBlur(boolean horizontal) {
		return COMMON + """
			void main() {
				ivec2 q = ivec2(gl_GlobalInvocationID.xy);
				ivec2 bs = (pc.info.xy + 3) / 4;
				if (q.x >= bs.x || q.y >= bs.y) return;
				ivec2 dir = %s;
				vec3 s = vec3(0.0);
				float ws = 0.0;
				for (int i = -8; i <= 8; i++) {
					float w = exp(-float(i * i) / 24.0);
					ivec2 t = clamp(q + dir * i, ivec2(0), bs - 1);
					s += %s * w;
					ws += w;
				}
				imageStore(%s, q, vec4(s / ws, 1.0));
			}
			""".formatted(horizontal ? "ivec2(1, 0)" : "ivec2(0, 1)",
				horizontal ? "imageLoad(bloomA, t).rgb" : "imageLoad(bloomB, t).rgb",
				horizontal ? "bloomB" : "bloomA");
	}

	/** Final step: add bloom and grade the colours (more saturated, gentle S-curve), like a cinematic shader pack. */
	/**
	 * Sun shafts in the air ("god rays"): at quarter resolution, march the view ray through the first 64 blocks and
	 * trace a ray towards the sun from each step. Lit steps scatter sunlight towards the camera (mostly forward, so
	 * the rays show when looking towards the sun); steps shadowed by leaves, trunks and terrain leave dark gaps.
	 * Written into bloomB, which is free once the bloom blur is done.
	 */
	private static final String SHAFTS = COMMON + """
		// The soft glow around the sun when looking towards it. Whatever stands between a pixel and the sun takes its part
		// away, which leaves beams of light between trees and past the edges of buildings.
		float gHidden = 0.0; // how much the sun is covered, for pixels looking towards it

		float sunRays(ivec2 p, float d) {
			vec3 L = pc.light.xyz;
			vec3 V = normalize(posAt(p, 1e-5) - posAt(p, 1.0));
			float c = dot(V, L);
			if (c < 0.3) return 0.0;
			vec4 clip = inverse(pc.invViewProj) * vec4(L * 2000.0, 1.0);
			if (clip.w <= 0.0) return 0.0;
			vec2 sun = (clip.xy / clip.w * 0.5 + 0.5) * vec2(pc.info.xy);
			// how much of the sun itself stands behind something: then the beams past its edges get stronger
			float hidden = 0.0;
			float r = 0.02 * float(pc.info.y);
			for (int i = 0; i < 8; i++) {
				float an = float(i) * 0.7854;
				ivec2 s = ivec2(sun + vec2(cos(an), sin(an)) * r * (i % 2 == 0 ? 1.0 : 0.4));
				if (all(greaterThanEqual(s, ivec2(0))) && all(lessThan(s, pc.info.xy)) && texelFetch(depthTex, s, 0).r > 0.0) hidden += 0.125;
			}
			gHidden = hidden * smoothstep(0.3, 0.6, c);
			// how much of the way to the sun is open sky, most of all close to it
			const int N = 24;
			float jit = ign(vec2(p) * 0.25 + vec2(31.0, 13.0));
			float open = 0.0, ws = 0.0;
			for (int i = 0; i < N; i++) {
				float f = (float(i) + jit) / float(N);
				ivec2 s = ivec2(mix(vec2(p), sun, f));
				float w = mix(0.15 + f * f, 0.5, hidden);
				bool inside = all(greaterThanEqual(s, ivec2(0))) && all(lessThan(s, pc.info.xy));
				if (!inside || texelFetch(depthTex, s, 0).r <= 0.0) open += w;
				ws += w;
			}
			open /= ws;
			float a = acos(clamp(c, -1.0, 1.0));
			// a tight glow around the disc in a wide, faint one; the beams come from what stands in the way
			float glow = 0.5 * exp(-a * 11.0) + mix(0.3, 0.75, hidden) * exp(-a * 3.5);
			return glow * smoothstep(0.1, 0.95, open) * smoothstep(0.3, 0.6, c) * (d <= 0.0 ? 1.0 : 0.75);
		}

		void main() {
			ivec2 q = ivec2(gl_GlobalInvocationID.xy);
			ivec2 bs = (pc.info.xy + 3) / 4;
			if (q.x >= bs.x || q.y >= bs.y) return;
			int steps = int(pc.quality.y);
			if (pc.uw.x > 0.5) {
				// camera under water: light shafts through the waves (see underwater())
				float accU = 0.0;
				if (steps > 0 && pc.light.y > 0.05 && pc.params.x > 0.0 && pc.params.z == 0.0) {
					ivec2 pu = min(q * 4 + 2, pc.info.xy - 1);
					float du = texelFetch(depthTex, pu, 0).r;
					vec2 ndcU = (vec2(pu) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
					vec4 wu = pc.invViewProj * vec4(ndcU, max(du, 1e-5), 1.0);
					vec3 PU = wu.xyz / wu.w;
					float distU = du <= 0.0 ? 72.0 : length(PU);
					vec3 VU = normalize(PU);
					float surf = pc.uw.y, camY = pc.sunDir.w;
					float maxT = min(distU, 40.0);
					float jit = ign(vec2(q) + vec2(3.0, 11.0));
					for (int i = 0; i < steps; i++) {
						float tt = (float(i) + jit) / float(steps) * maxT;
						vec3 x = VU * tt;
						float wy = camY + x.y;
						if (wy > surf) break;
						float toSurf = (surf - wy) / pc.light.y;
						rayQueryEXT rq;
						rayQueryInitializeEXT(rq, tlas, gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsOpaqueEXT, 0x01, x + pc.cam.xyz, 0.02, pc.light.xyz, toSurf);
						while (rayQueryProceedEXT(rq)) {}
						if (rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT) continue;
						vec2 exitXZ = pc.world.xy + x.xz + pc.light.xz * toSurf;
						float shaft = smoothstep(0.3, 0.85, vnoise(exitXZ * 0.42 + vec2(pc.sky.w * 0.21, pc.sky.w * 0.13)));
						accU += shaft * exp(-0.09 * tt - 0.035 * toSurf);
					}
					accU *= maxT / float(steps);
				}
				imageStore(bloomB, q, vec4(0.0, 0.0, accU, 1.0));
				return;
			}
			if (steps <= 0 || pc.extra2.x < 0.5 || pc.light.y < 0.0 || pc.params.x < 0.01 || pc.uw.x > 0.5 || pc.params.z != 0.0) {
				imageStore(bloomB, q, vec4(0.0));
				return;
			}
			ivec2 p = min(q * 4 + 2, pc.info.xy - 1);
			float d = texelFetch(depthTex, p, 0).r;
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
			vec4 w = pc.invViewProj * vec4(ndc, max(d, 1e-5), 1.0);
			vec3 P = w.xyz / w.w;
			float dist = d <= 0.0 ? 1e9 : length(P);
			vec3 V = normalize(P);
			float maxT = min(dist, 64.0);
			float jit = ign(vec2(q) + vec2(5.0, 23.0));
			float acc = 0.0;
			for (int i = 0; i < steps; i++) {
				float t = (float(i) + jit) / float(steps) * maxT;
				vec3 x = V * t + pc.cam.xyz;
				rayQueryEXT rq;
				rayQueryInitializeEXT(rq, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0x01, x, 0.02, pc.light.xyz, 160.0);
				while (rayQueryProceedEXT(rq)) {}
				if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) acc += exp(-t * 0.012);
			}
			acc *= maxT / float(steps);
			// what fully open air would give: subtracting part of it leaves the rays and the dark gaps between them
			// instead of a flat milky glow over everything. The subtraction happens in the composite, after the blur:
			// done here per pixel it turned the step jitter noise into bright dots
			float open = (1.0 - exp(-maxT * 0.012)) / 0.012;
			float sub = 0.55 * open * smoothstep(0.0, 1.0, maxT / 64.0);
			float rays = sunRays(p, d);
			// full strength only with the sun covered: in the open it would burn out the sky around it
			float k = d <= 0.0 ? mix(0.35, 1.1, gHidden) : mix(1.0, 1.6, gHidden);
			imageStore(bloomB, q, vec4(acc * k, sub * k, 0.0, rays));
		}
		""";

	private static final String COMPOSITE = COMMON + """
		float gSunGlow = 0.0; // how much of the sun's glow lies over this pixel

		vec3 shaftsAt(ivec2 p) {
			ivec2 bs = (pc.info.xy + 3) / 4;
			vec2 f = (vec2(p) + 0.5) / 4.0 - 0.5;
			ivec2 i0 = ivec2(floor(f));
			vec2 fr = fract(f);
			// 6x6 quarter-res taps with tent weights over a 3x wider footprint: smooths the per-pixel step jitter
			vec4 s = vec4(0.0);
			float ws = 0.0;
			for (int y = -2; y <= 3; y++) {
				for (int x = -2; x <= 3; x++) {
					vec2 dd = vec2(float(x), float(y)) - fr;
					float w = max(0.0, 1.0 - abs(dd.x) / 3.0) * max(0.0, 1.0 - abs(dd.y) / 3.0);
					s += imageLoad(bloomB, clamp(i0 + ivec2(x, y), ivec2(0), bs - 1)) * w;
					ws += w;
				}
			}
			s /= max(ws, 1e-4);
			if (pc.uw.x > 0.5) {
				// under-water shafts, blurred like the ones in the air
				vec3 VU = normalize(posAt(p, 1e-5) - posAt(p, 1.0));
				float phaseU = 0.35 + 1.8 * pow(max(dot(VU, pc.light.xyz), 0.0), 4.0);
				return sunColor() * vec3(0.6, 0.95, 0.9) * s.z * phaseU * 0.13 * pc.params.x;
			}
			if (pc.quality.y <= 0.0 || pc.extra2.x < 0.5 || pc.light.y < 0.0 || pc.params.x < 0.01 || pc.uw.x > 0.5 || pc.params.z != 0.0) return vec3(0.0);
			gSunGlow = clamp(s.w * pc.params.x * RT_SUN_SHAFTS, 0.0, 1.0);
			float acc = max(s.x - s.y, 0.0) + 0.12 * s.x;
			// from two points: with view bobbing a single point near the eye gave a direction that swayed with every step
			vec3 V = normalize(posAt(p, 1e-5) - posAt(p, 1.0));
			// Henyey-Greenstein-like forward peak + a little isotropic scattering
			float VdL = dot(V, pc.light.xyz);
			float g = 0.7;
			float hg = (1.0 - g * g) / pow(1.0 + g * g - 2.0 * g * VdL, 1.5) / 12.566;
			// eased towards a limit (the sun disc itself is the sky's and bloom's job); a hard min() here drew a flat
			// disc with a visible rim around the sun
			float phase = hg / sqrt(1.0 + hg * hg / (0.45 * 0.45)) + 0.003;
			// low sun: longer, warmer rays; rain thickens the air
			float density = 0.006 * mix(2.6, 2.0, smoothstep(0.04, 0.45, pc.light.y)) * (1.0 + 2.0 * pc.world.w);
			return sunColor() * acc * phase * density * pc.params.x * RT_SUN_SHAFTS;
		}

		vec3 bloomAt(ivec2 p) {
			ivec2 bs = (pc.info.xy + 3) / 4;
			vec2 f = (vec2(p) + 0.5) / 4.0 - 0.5;
			ivec2 i0 = ivec2(floor(f));
			vec2 fr = fract(f);
			vec3 a = imageLoad(bloomA, clamp(i0, ivec2(0), bs - 1)).rgb;
			vec3 b = imageLoad(bloomA, clamp(i0 + ivec2(1, 0), ivec2(0), bs - 1)).rgb;
			vec3 c = imageLoad(bloomA, clamp(i0 + ivec2(0, 1), ivec2(0), bs - 1)).rgb;
			vec3 d = imageLoad(bloomA, clamp(i0 + ivec2(1, 1), ivec2(0), bs - 1)).rgb;
			return mix(mix(a, b, fr.x), mix(c, d, fr.x), fr.y);
		}

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			if (p.x >= pc.info.x || p.y >= pc.info.y) return;
			vec4 col = imageLoad(outImg, p);
			vec3 shafts = shaftsAt(p);
			// blended in, not added: white added to a blue sky turns into a cyan ring around the sun
			vec3 c = mix(col.rgb, max(col.rgb, sunColor() * vec3(1.0, 0.94, 0.78)), gSunGlow) + bloomAt(p) * pc.extra.y + shafts;
			if (pc.extra.w > 0.5) c = rtGrade(c, p); // saturation + contrast, or the shader pack's grade
			imageStore(outImg, p, vec4(c, col.a));
		}
		""";

	private static final float AO_STRENGTH = Float.parseFloat(System.getProperty("rtcraft.aoStrength", "0.7"));
	private static final float GI_STRENGTH = Float.parseFloat(System.getProperty("rtcraft.giStrength", "1.6"));
	private static final int AO_RAYS = Math.max(0, Integer.getInteger("rtcraft.aoRays", 3));
	private static final float TORCH_SHADOWS = Float.parseFloat(System.getProperty("rtcraft.lightShadows", "1.0"));
	private static final float BLOOM = Float.parseFloat(System.getProperty("rtcraft.bloom", "0.45"));
	private static final float MOON_STRENGTH = Float.parseFloat(System.getProperty("rtcraft.moonShadows", "0.12"));

	private final VulkanDevice vd;
	private final VkDevice dev;
	private final GpuAlloc alloc;
	private final long dsLayout, dsPool, pipeLayout, sampler;
	private long surfacePipeline, tracePipeline, resolvePipeline, bloomDownPipeline, bloomHPipeline, bloomVPipeline, compositePipeline, shaftsPipeline;
	private int packGeneration;
	private final GpuAlloc.Buf dummyHeights;
	private final EntityAccel entities;
	private boolean tracingEntities;
	private GpuAlloc.Img out, mask, ao, bloomA, bloomB, glassImg, surfDepth, surfColor, motionDepth;
	/** The level's colour and depth before translucent blocks; opaqueFresh: taken this frame. */
	private com.mojang.blaze3d.pipeline.MainTarget opaque;
	private boolean opaqueFresh;
	private boolean motionFresh;
	private int noiseFrame;
	private boolean imagesFresh;
	// LabPBR maps (PbrMaterials): one texture array layer per block texture
	private GpuAlloc.Img pbrN, pbrS;
	private GpuAlloc.Buf pbrUpload;
	private int pbrGen = -1, pbrLayers, pbrRes = 1;
	private final GpuAlloc.Buf zeroTable;
	private final Matrix4f projection = new Matrix4f();
	private boolean haveProjection;
	private boolean loggedFirstFrame;
	// GPU timing: a ring of timestamp pairs, read back a few frames later without waiting
	private static final int TIMING_SLOTS = 4;
	private final long queryPool;
	private final double tickNs;
	private final boolean[] slotUsed = new boolean[TIMING_SLOTS];
	private int slot;
	private double gpuMsSum;
	private int gpuSamples;
	private long lastTimingLog = System.nanoTime();
	private int lastW, lastH;

	RtShadows(VulkanDevice vulkanDevice) {
		this.vd = vulkanDevice;
		this.dev = vulkanDevice.vkDevice();
		this.alloc = new GpuAlloc(this.dev);
		this.dummyHeights = this.alloc.create(16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		this.zeroTable = this.alloc.create(16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		MemoryUtil.memSet(this.zeroTable.mapped, 0, 16);
		this.zeroTable.flush();
		this.entities = new EntityAccel(this.dev, this.alloc);
		long t0 = System.nanoTime();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
			vkGetPhysicalDeviceProperties(this.dev.getPhysicalDevice(), props);
			if (props.limits().maxPushConstantsSize() < PUSH_BYTES) {
				throw new IllegalStateException("GPU allows only " + props.limits().maxPushConstantsSize() + " bytes of push constants");
			}

			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(25, stack);
			int[] types = {
				VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
				VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
				VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
				VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
				VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER};
			for (int i = 0; i < types.length; i++) {
				b.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			}
			check(vkCreateDescriptorSetLayout(this.dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, lb), "dsLayout");
			this.dsLayout = lb.get(0);

			int sets = 32;
			VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(4, stack);
			ps.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(sets * 2);
			ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sets * 7);
			ps.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets * 12);
			ps.get(3).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(sets * 4);
			check(vkCreateDescriptorPool(this.dev, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(sets).pPoolSizes(ps), null, lb), "dsPool");
			this.dsPool = lb.get(0);

			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
			check(vkCreatePipelineLayout(this.dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			this.packGeneration = RtShaderPack.generation();
			long[] pipes;
			try {
				pipes = buildPipelines(stack, RtShaderPack.state());
			} catch (RuntimeException e) {
				if (RtShaderPack.state().builtIn()) throw e;
				RtShaderPack.reject(e.getMessage());
				pipes = buildPipelines(stack, RtShaderPack.state());
			}
			usePipelines(pipes);

			check(vkCreateQueryPool(this.dev, VkQueryPoolCreateInfo.calloc(stack).sType$Default()
				.queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(TIMING_SLOTS * 2), null, lb), "queryPool");
			this.queryPool = lb.get(0);
			this.tickNs = props.limits().timestampPeriod();

			check(vkCreateSampler(this.dev, VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
			this.sampler = lb.get(0);
		}
		RTCraftClient.LOG.info("RT shadows ready ({} rays/pixel + edge-aware denoise, shaders built in {} ms){}", RAYS,
			String.format("%.1f", (System.nanoTime() - t0) / 1e6), enabled ? "" : " but DISABLED by -Drtcraft.noShadows");
	}

	/** Compiles every pass with the given shader pack; on failure destroys what was made and rethrows. */
	private long[] buildPipelines(MemoryStack stack, RtShaderPack.State pack) {
		String pre = RtShaderPack.defines(pack) + PACK_DEFAULTS + RtShaderPack.hooks(pack) + "\n" + PACK_DEFAULT_HOOKS;
		String[][] passes = {
			{"rtcraft_shadow_trace.comp", TRACE}, {"rtcraft_shadow_resolve.comp", RESOLVE},
			{"rtcraft_bloom_down.comp", BLOOM_DOWN}, {"rtcraft_bloom_h.comp", bloomBlur(true)},
			{"rtcraft_bloom_v.comp", bloomBlur(false)}, {"rtcraft_composite.comp", COMPOSITE}, {"rtcraft_sun_shafts.comp", SHAFTS},
			{"rtcraft_surface.comp", SURFACE}};
		long[] out = new long[passes.length];
		int made = 0;
		try {
			for (String[] pass : passes) {
				out[made] = createPipeline(stack, pass[0], pass[1].replace(PACK_MARKER, pre));
				made++;
			}
			return out;
		} catch (RuntimeException e) {
			for (int i = 0; i < made; i++) vkDestroyPipeline(this.dev, out[i], null);
			throw e;
		}
	}

	private void usePipelines(long[] p) {
		this.tracePipeline = p[0];
		this.resolvePipeline = p[1];
		this.bloomDownPipeline = p[2];
		this.bloomHPipeline = p[3];
		this.bloomVPipeline = p[4];
		this.compositePipeline = p[5];
		this.shaftsPipeline = p[6];
		this.surfacePipeline = p[7];
	}

	private void destroyPipelines() {
		for (long pipe : new long[] {this.tracePipeline, this.resolvePipeline, this.bloomDownPipeline, this.bloomHPipeline,
				this.bloomVPipeline, this.compositePipeline, this.shaftsPipeline, this.surfacePipeline}) {
			if (pipe != 0) vkDestroyPipeline(this.dev, pipe, null);
		}
	}

	/** A resource reload changed the active RTCraft shader pack: recompile (rare, so waiting for the GPU is fine). */
	private void reloadShaderPack() {
		this.packGeneration = RtShaderPack.generation();
		RtShaderPack.State pack = RtShaderPack.state();
		long t0 = System.nanoTime();
		long[] fresh;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			try {
				fresh = buildPipelines(stack, pack);
			} catch (RuntimeException e) {
				if (pack.builtIn()) {
					RTCraftClient.LOG.error("RTCraft: built-in shaders failed to compile", e);
					return;
				}
				RtShaderPack.reject(e.getMessage());
				fresh = buildPipelines(stack, RtShaderPack.state());
			}
		}
		vkDeviceWaitIdle(this.dev);
		destroyPipelines();
		usePipelines(fresh);
		RTCraftClient.LOG.info("RTCraft shaders rebuilt for {} in {} ms", RtShaderPack.state().builtIn() ? "the built-in look"
			: "shader pack " + RtShaderPack.state().name(), String.format("%.1f", (System.nanoTime() - t0) / 1e6));
	}

	private long createPipeline(MemoryStack stack, String name, String source) {
		ByteBuffer spirv = ShaderCompiler.compileCompute(name, source);
		try {
			LongBuffer lb = stack.mallocLong(1);
			check(vkCreateShaderModule(this.dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, lb), "vkCreateShaderModule");
			long module = lb.get(0);
			VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
			cpci.get(0).sType$Default().layout(this.pipeLayout);
			cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
			check(vkCreateComputePipelines(this.dev, VK_NULL_HANDLE, cpci, null, lb), "pipeline " + name);
			vkDestroyShaderModule(this.dev, module, null);
			return lb.get(0);
		} finally {
			MemoryUtil.memFree(spirv);
		}
	}

	/** Projection used for the level this frame (with view bobbing), captured from GameRenderer. */
	public void setProjection(Matrix4f m) {
		this.projection.set(m);
		this.haveProjection = true;
	}

	/** True when this frame's pass will replace the sky (so vanilla clouds should not be drawn). */
	public boolean drawsOwnSky(SkyRenderState sky) {
		return enabled && RtConfig.enabled() && RtConfig.customSky() && debug == 0 && this.haveProjection
			&& sky.skybox == DimensionType.Skybox.OVERWORLD && !OtherShaders.active()
			&& RtContext.world() != null && RtContext.world().tlas() != 0;
	}

	/** World Y of the water surface above the camera when the camera is in water, else NaN. */
	private static float waterSurfaceAbove(CameraRenderState cam) {
		if (cam.fogType != net.minecraft.world.level.material.FogType.WATER) return Float.NaN;
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null) return Float.NaN;
		net.minecraft.core.BlockPos.MutableBlockPos pos = cam.blockPos.mutable();
		int top = Integer.MIN_VALUE;
		for (int i = 0; i < 96; i++) {
			if (!mc.level.getFluidState(pos).is(net.minecraft.tags.FluidTags.WATER)) break;
			top = pos.getY();
			pos.move(0, 1, 0);
		}
		return top == Integer.MIN_VALUE ? (float) cam.pos.y + 1f : top + 0.889f;
	}

	private static final boolean WET = Boolean.parseBoolean(System.getProperty("rtcraft.wetness", "true"));

	/** (Re)creates the PBR texture arrays when the resource packs changed; the copy is recorded by {@link #recordPbrUpload}. */
	private void preparePbr() {
		int gen = PbrMaterials.generation();
		if (gen == this.pbrGen && this.pbrN != null) return;
		this.pbrGen = gen;
		PbrMaterials.Set s = PbrMaterials.current();
		GpuAlloc.Img oldN = this.pbrN, oldS = this.pbrS;
		if (oldN != null) RtContext.defer(() -> { oldN.free(); oldS.free(); });
		if (this.pbrUpload != null) {
			GpuAlloc.Buf st = this.pbrUpload;
			RtContext.defer(st::free);
		}
		boolean have = s.count() > 0 && s.normal() != null;
		int layers = have ? s.count() : 1, res = have ? s.res() : 1;
		int usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
		this.pbrN = this.alloc.createImage(res, res, layers, VK_FORMAT_R8G8B8A8_UNORM, usage);
		this.pbrS = this.alloc.createImage(res, res, layers, VK_FORMAT_R8G8B8A8_UNORM, usage);
		this.pbrLayers = have ? layers : 0;
		this.pbrRes = res;
		long bytes = (long) res * res * layers * 4;
		GpuAlloc.Buf st = this.alloc.create(bytes * 2, VK_BUFFER_USAGE_TRANSFER_SRC_BIT, GpuAlloc.Kind.UPLOAD, 16);
		if (have) {
			MemoryUtil.memIntBuffer(st.mapped, s.normal().length).put(s.normal());
			MemoryUtil.memIntBuffer(st.mapped + bytes, s.specular().length).put(s.specular());
			PbrMaterials.releasePixels(); // the GPU copy is all that is needed from here on
		} else {
			MemoryUtil.memSet(st.mapped, 0, bytes * 2);
		}
		st.flush();
		this.pbrUpload = st;
		if (have) RTCraftClient.LOG.info("RTCraft PBR: uploaded {} layers at {}x{} ({} MB)", layers, res, res, bytes * 2 / (1024 * 1024));
	}

	private void recordPbrUpload(MemoryStack stack, VkCommandBuffer cb) {
		if (this.pbrUpload == null) return;
		int layers = Math.max(this.pbrLayers, 1);
		long[] imgs = {this.pbrN.image, this.pbrS.image};
		VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(2, stack);
		for (int i = 0; i < 2; i++) {
			ib.get(i).sType$Default().srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
				.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
				.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(imgs[i]);
			ib.get(i).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(layers);
		}
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, ib);
		long bytes = (long) this.pbrRes * this.pbrRes * layers * 4;
		for (int i = 0; i < 2; i++) {
			VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack).bufferOffset(i * bytes);
			region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(layers);
			region.imageExtent().set(this.pbrRes, this.pbrRes, 1);
			vkCmdCopyBufferToImage(cb, this.pbrUpload.buffer, imgs[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
		}
		for (int i = 0; i < 2; i++) {
			ib.get(i).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
				.oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_GENERAL);
		}
		vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
		GpuAlloc.Buf st = this.pbrUpload;
		RtContext.defer(st::free);
		this.pbrUpload = null;
	}

	/** Light level and packed RGB (r | g << 8 | b << 16) of a light source held in either hand, or {0, 0}. */
	private static int[] handLight() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || !Boolean.parseBoolean(System.getProperty("rtcraft.handLight", "true"))) return new int[] {0, 0};
		int best = 0;
		float[] col = null;
		for (net.minecraft.world.item.ItemStack st : new net.minecraft.world.item.ItemStack[] {mc.player.getMainHandItem(), mc.player.getOffhandItem()}) {
			if (st.isEmpty()) continue;
			net.minecraft.world.level.block.Block b;
			int level;
			if (st.is(net.minecraft.world.item.Items.LAVA_BUCKET)) {
				b = net.minecraft.world.level.block.Blocks.LAVA;
				level = 15;
			} else {
				b = net.minecraft.world.level.block.Block.byItem(st.getItem());
				level = b.defaultBlockState().getLightEmission();
			}
			if (level > best) {
				best = level;
				col = WorldAccel.lightColourOf(b);
			}
		}
		if (best == 0) return new int[] {0, 0};
		int packed = Math.round(col[0] * 255f) | Math.round(col[1] * 255f) << 8 | Math.round(col[2] * 255f) << 16;
		return new int[] {best, packed};
	}

	/** 1 with night vision (or conduit power under water), like vanilla's brightening. */
	private static float nightVision() {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return 0f;
		if (mc.player.hasEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION)) return 1f;
		if (mc.player.hasEffect(net.minecraft.world.effect.MobEffects.CONDUIT_POWER) && mc.player.isUnderWater()) return 1f;
		return 0f;
	}

	/** Records mobs and players around the camera for this frame's rays. */
	public void captureEntities(net.minecraft.client.renderer.entity.EntityRenderDispatcher dispatcher, CameraRenderState cam, SkyRenderState sky) {
		this.tracingEntities = wantsOpaque(sky);
		if (this.tracingEntities) this.entities.capture(dispatcher, cam);
	}

	/** True while mobs have ray traced shadows (so the game's round ones are not needed). */
	public boolean tracesEntities() {
		return this.tracingEntities;
	}

	/** Whether the RT passes will run on a level with this sky (so a copy of its opaque part is worth taking). */
	public boolean wantsOpaque(SkyRenderState sky) {
		return enabled && RtConfig.enabled() && sky.skybox == DimensionType.Skybox.OVERWORLD
			&& RtContext.world() != null && RtContext.world().tlas() != 0 && !OtherShaders.active();
	}

	/** Keeps the level as it is before translucent blocks are drawn. Must be called outside of a render pass. */
	public void captureOpaque(RenderTarget main) {
		if (main.width <= 0 || main.height <= 0) return;
		if (this.opaque == null) this.opaque = new com.mojang.blaze3d.pipeline.MainTarget(main.width, main.height);
		else if (this.opaque.width != main.width || this.opaque.height != main.height) this.opaque.resize(main.width, main.height);
		if (this.opaque.width != main.width || this.opaque.height != main.height) return;
		this.opaque.copyDepthFrom(main);
		this.opaque.copyColorFrom(main);
		this.opaqueFresh = true;
	}

	/** Depth for DLSS motion vectors (through clear glass: of what is behind it), or 0 if not made this frame. */
	long takeMotionDepth(int w, int h) {
		boolean ok = this.motionFresh && this.motionDepth != null && this.motionDepth.width == w && this.motionDepth.height == h;
		this.motionFresh = false;
		return ok ? this.motionDepth.view : 0L;
	}

	/** Records the shadow passes into the game's command stream. Called on the render thread after the level frame graph ran. */
	public void render(RenderTarget main, CameraRenderState cam, SkyRenderState sky) {
		if (!enabled || !RtConfig.enabled() || !this.haveProjection || OtherShaders.active()) return;
		if (sky.skybox != DimensionType.Skybox.OVERWORLD) return;
		WorldAccel world = RtContext.world();
		if (world == null || world.tlas() == 0) return;
		if (this.packGeneration != RtShaderPack.generation()) reloadShaderPack();
		if (!(main.getColorTexture() instanceof VulkanGpuTexture color) || !(main.getDepthTexture() instanceof VulkanGpuTexture)) return;
		if (!(main.getColorTextureView() instanceof VulkanGpuTextureView colorView)
			|| !(main.getDepthTextureView() instanceof VulkanGpuTextureView depthView)) return;
		int w = main.width, h = main.height;
		if (w <= 0 || h <= 0) return;

		// light direction, matching SkyRenderer: rotate Y by -90 degrees, then X by the celestial angle
		float rain = sky.rainBrightness;
		Vector3f light = new Vector3f((float) -Math.sin(sky.sunAngle), (float) Math.cos(sky.sunAngle), 0f);
		float strength = smooth(0.0f, 0.12f, light.y) * rain;
		if (light.y <= 0f) {
			light.set((float) -Math.sin(sky.moonAngle), (float) Math.cos(sky.moonAngle), 0f);
			strength = MOON_STRENGTH * smooth(0.0f, 0.12f, light.y) * rain; // moonlight: faint, soft shadows only
		}
		boolean sunIsLight = light.y > 0f && (float) Math.cos(sky.sunAngle) > 0f;
		strength *= STRENGTH;

		if (this.out == null || this.out.width != w || this.out.height != h) {
			for (GpuAlloc.Img old : new GpuAlloc.Img[] {this.out, this.mask, this.ao, this.bloomA, this.bloomB, this.glassImg,
					this.surfDepth, this.surfColor, this.motionDepth}) {
				if (old != null) RtContext.defer(old::free);
			}
			int bw = (w + 3) / 4, bh = (h + 3) / 4;
			this.out = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			this.mask = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT);
			this.ao = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT);
			this.bloomA = this.alloc.createImage(bw, bh, VK_FORMAT_R16G16B16A16_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT);
			this.bloomB = this.alloc.createImage(bw, bh, VK_FORMAT_R16G16B16A16_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT);
			this.glassImg = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT);
			int both = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
			this.surfDepth = this.alloc.createImage(w, h, VK_FORMAT_R32_SFLOAT, both);
			this.surfColor = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, both);
			this.motionDepth = this.alloc.createImage(w, h, VK_FORMAT_R32_SFLOAT, both);
			this.imagesFresh = true;
		}

		Matrix4f invViewProj = new Matrix4f(this.projection).mul(cam.viewRotationMatrix).invert();
		GpuAlloc.Buf heights = world.heights();

		VulkanCommandEncoder enc = this.vd.createCommandEncoder();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			int r = vkAllocateDescriptorSets(this.dev, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(this.dsPool).pSetLayouts(stack.longs(this.dsLayout)), lb);
			if (r != VK_SUCCESS) return; // pool exhausted by frames still in flight: skip this frame
			long set = lb.get(0);
			long pool = this.dsPool;
			VkDevice d = this.dev;
			RtContext.defer(() -> vkFreeDescriptorSets(d, pool, set));

			VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
				.sType$Default().pAccelerationStructures(stack.longs(world.tlas()));
			preparePbr();
			VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(25, stack);
			wr.get(0).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0)
				.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			wr.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(this.surfDepth.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(2).sType$Default().dstSet(set).dstBinding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(this.surfColor.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(3).sType$Default().dstSet(set).dstBinding(3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.out.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			GpuAlloc.Buf hb = heights != null ? heights : this.dummyHeights;
			wr.get(4).sType$Default().dstSet(set).dstBinding(4).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(hb.buffer).offset(0).range(VK_WHOLE_SIZE));
			wr.get(5).sType$Default().dstSet(set).dstBinding(5).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.mask.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			GpuAlloc.Img[] extraImgs = {this.ao, this.bloomA, this.bloomB};
			for (int i = 0; i < 3; i++) {
				wr.get(6 + i).sType$Default().dstSet(set).dstBinding(6 + i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(extraImgs[i].view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			}
			GpuAlloc.Buf lightBuf = world.lights();
			wr.get(9).sType$Default().dstSet(set).dstBinding(9).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer((lightBuf != null ? lightBuf : this.dummyHeights).buffer).offset(0).range(VK_WHOLE_SIZE));
			GpuAlloc.Buf matTable = world.materialTable(); // PBR face materials and glass colours
			wr.get(10).sType$Default().dstSet(set).dstBinding(10).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer((matTable != null ? matTable : this.zeroTable).buffer).offset(0).range(VK_WHOLE_SIZE));
			wr.get(11).sType$Default().dstSet(set).dstBinding(11).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.pbrN.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(12).sType$Default().dstSet(set).dstBinding(12).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.pbrS.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(13).sType$Default().dstSet(set).dstBinding(13).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.glassImg.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			// without a copy from before the translucent blocks (another renderer drew them) there is nothing behind them
			long backDepth = depthView.vkImageView(), backColor = colorView.vkImageView();
			if (this.opaqueFresh && this.opaque.width == w && this.opaque.height == h
				&& this.opaque.getDepthTextureView() instanceof VulkanGpuTextureView od && this.opaque.getColorTextureView() instanceof VulkanGpuTextureView oc) {
				backDepth = od.vkImageView();
				backColor = oc.vkImageView();
			}
			this.opaqueFresh = false;
			long[] sampled = {depthView.vkImageView(), colorView.vkImageView(), backDepth, backColor};
			for (int i = 0; i < 4; i++) {
				wr.get(14 + i).sType$Default().dstSet(set).dstBinding(14 + i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(sampled[i]).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			}
			GpuAlloc.Img[] surf = {this.surfDepth, this.surfColor, this.motionDepth};
			for (int i = 0; i < 3; i++) {
				wr.get(18 + i).sType$Default().dstSet(set).dstBinding(18 + i).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
					.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(surf[i].view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			}
			this.entities.prepare(stack, (float) (cam.pos.x - world.originX()), (float) (cam.pos.y - world.originY()), (float) (cam.pos.z - world.originZ()));
			VkWriteDescriptorSetAccelerationStructureKHR entWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
				.sType$Default().pAccelerationStructures(stack.longs(this.entities.tlas()));
			wr.get(21).sType$Default().pNext(entWrite.address()).dstSet(set).dstBinding(21)
				.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			wr.get(22).sType$Default().dstSet(set).dstBinding(22).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(this.entities.quadBuffer()).offset(0).range(VK_WHOLE_SIZE));
			var blocks = (VulkanGpuTextureView) Minecraft.getInstance().getTextureManager()
				.getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS).textureView();
			wr.get(24).sType$Default().dstSet(set).dstBinding(24).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(blocks.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(23).sType$Default().dstSet(set).dstBinding(23).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.entities.atlasView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			vkUpdateDescriptorSets(this.dev, wr, null);

			VkCommandBuffer cb = enc.allocateAndBeginTransientCommandBuffer();
			recordPbrUpload(stack, cb);
			readTiming(stack);
			int q0 = this.slot * 2;
			vkCmdResetQueryPool(cb, this.queryPool, q0, 2);
			vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, this.queryPool, q0);
			// last frame's traces and the game's texture uploads -> this frame's entity geometry
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				VK_PIPELINE_STAGE_TRANSFER_BIT | org.lwjgl.vulkan.KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT
					| VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | org.lwjgl.vulkan.KHRAccelerationStructure.VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
			this.entities.record(stack, cb);
			// level rendering (and the tick's TLAS build) -> our reads
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
			if (this.imagesFresh) {
				long[] imgs = {this.out.image, this.mask.image, this.ao.image, this.bloomA.image, this.bloomB.image, this.glassImg.image,
					this.surfDepth.image, this.surfColor.image, this.motionDepth.image};
				VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(imgs.length, stack);
				for (int i = 0; i < imgs.length; i++) {
					ib.get(i).sType$Default()
						.srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT)
						.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
						.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
						.image(imgs[i]);
					ib.get(i).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
				}
				vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
				this.imagesFresh = false;
			}

			this.noiseFrame = RtUpscale.dlssActive() ? this.noiseFrame + 1 & 63 : 0;
			RtConfig.Quality q = RtConfig.quality();
			ByteBuffer push = stack.malloc(PUSH_BYTES);
			invViewProj.get(0, push);
			push.putFloat(64, (float) (cam.pos.x - world.originX()));
			push.putFloat(68, (float) (cam.pos.y - world.originY()));
			push.putFloat(72, (float) (cam.pos.z - world.originZ()));
			push.putFloat(76, RtConfig.water() ? 1f : 0f);
			push.putFloat(80, light.x).putFloat(84, light.y).putFloat(88, light.z).putFloat(92, SOFTNESS);
			push.putFloat(96, strength).putFloat(100, WorldAccel.radiusBlocks()).putFloat(104, debug).putFloat(108, TINT);
			push.putInt(112, w).putInt(116, h).putInt(120, Integer.getInteger("rtcraft.shadowRays", q.shadowRays)).putInt(124, heights != null ? 1 | this.noiseFrame << 8 : 0);
			push.putFloat(128, sky.skyColor.x()).putFloat(132, sky.skyColor.y()).putFloat(136, sky.skyColor.z());
			push.putFloat(140, (float) ((System.nanoTime() - START) / 1e9 % 3600.0));
			boolean grade = RtConfig.cinematic();
			push.putFloat(144, RtShaderPack.number("aoStrength", AO_STRENGTH)).putFloat(148, grade ? RtShaderPack.number("bloom", BLOOM) : 0f).putFloat(152, Integer.getInteger("rtcraft.aoRays", q.aoRays)).putFloat(156, grade ? 1f : 0f);
			push.putFloat(160, sunIsLight ? 1f : 0f).putFloat(164, RtConfig.customSky() ? 1f : 0f)
				.putFloat(168, lightBuf != null ? 1f : 0f).putFloat(172, TORCH_SHADOWS);
			push.putFloat(176, (float) -Math.sin(sky.sunAngle)).putFloat(180, (float) Math.cos(sky.sunAngle)).putFloat(184, 0f)
				.putFloat(188, (float) cam.pos.y);
			push.putFloat(192, (float) (cam.pos.x % 100000.0)).putFloat(196, (float) (cam.pos.z % 100000.0))
				.putFloat(200, Minecraft.getInstance().options.getEffectiveRenderDistance() * 16f).putFloat(204, rain);
			float surface = waterSurfaceAbove(cam);
			push.putFloat(208, Float.isNaN(surface) ? 0f : 1f).putFloat(212, Float.isNaN(surface) ? 0f : surface)
				.putFloat(216, nightVision()).putFloat(220, RtConfig.gi() ? RtShaderPack.number("giStrength", GI_STRENGTH) : 0f);
			int[] hand = handLight();
			boolean pbrOn = this.pbrLayers > 0 && world.materialTable() != null && RtConfig.quality().ordinal() >= RtConfig.Quality.LOW.ordinal();
			float wet = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.getRainLevel(1f) : 0f;
			push.putFloat(240, (float) (sky.moonPhase.ordinal() * Math.PI / 4.0)).putFloat(244, pbrOn ? 1f : 0f)
				.putFloat(248, this.pbrRes).putFloat(252, WET ? wet : 0f);
			push.putFloat(224, q.giRays).putFloat(228, grade ? q.shaftSteps : -q.shaftSteps).putFloat(232, hand[0]).putInt(236, hand[1]);

			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(set), null);
			vkCmdPushConstants(cb, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
			int gx = (w + 7) / 8, gy = (h + 7) / 8;
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.surfacePipeline);
			vkCmdDispatch(cb, gx, gy, 1);
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.tracePipeline);
			vkCmdDispatch(cb, gx, gy, 1);
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.resolvePipeline);
			vkCmdDispatch(cb, gx, gy, 1);
			if (debug == 0 && grade) {
				int bx = ((w + 3) / 4 + 7) / 8, by = ((h + 3) / 4 + 7) / 8;
				long[] bloomPasses = {this.bloomDownPipeline, this.bloomHPipeline, this.bloomVPipeline};
				for (long pipe : bloomPasses) {
					globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
						VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
					vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
					vkCmdDispatch(cb, bx, by, 1);
				}
				globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
				vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.shaftsPipeline);
				vkCmdDispatch(cb, bx, by, 1);
				globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
					VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
				vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.compositePipeline);
				vkCmdDispatch(cb, gx, gy, 1);
			}

			// compute wrote our image and read the main colour -> copy back into the main colour
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
			VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
			region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.extent().set(w, h, 1);
			vkCmdCopyImage(cb, this.out.image, VK_IMAGE_LAYOUT_GENERAL, color.vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
			vkCmdWriteTimestamp(cb, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, this.queryPool, q0 + 1);
			this.slotUsed[this.slot] = true;
			this.slot = (this.slot + 1) % TIMING_SLOTS;
			this.lastW = w;
			this.lastH = h;
			check(vkEndCommandBuffer(cb), "vkEndCommandBuffer");
			enc.execute(cb);
			this.motionFresh = true;
		}
		if (!this.loggedFirstFrame) {
			this.loggedFirstFrame = true;
			RTCraftClient.LOG.info("RT shadows: first frame traced at {}x{}, light dir ({}, {}, {}), strength {}",
				w, h, String.format("%.2f", light.x), String.format("%.2f", light.y), String.format("%.2f", light.z), String.format("%.2f", strength));
		}
	}

	/** Reads the oldest timestamp pair if the GPU has finished it, and logs the average cost every 10 seconds. */
	private void readTiming(MemoryStack stack) {
		if (!this.slotUsed[this.slot]) return;
		java.nio.LongBuffer res = stack.mallocLong(2);
		int r = vkGetQueryPoolResults(this.dev, this.queryPool, this.slot * 2, 2, res, 8, VK_QUERY_RESULT_64_BIT);
		this.slotUsed[this.slot] = false;
		if (r != VK_SUCCESS) return;
		this.gpuMsSum += (res.get(1) - res.get(0)) * this.tickNs / 1e6;
		this.gpuSamples++;
		long now = System.nanoTime();
		if (now - this.lastTimingLog > 10_000_000_000L && this.gpuSamples > 0) {
			RTCraftClient.LOG.info("RTCraft GPU time: {} ms per frame at {}x{} ({} frames)",
				String.format("%.2f", this.gpuMsSum / this.gpuSamples), this.lastW, this.lastH, this.gpuSamples);
			this.gpuMsSum = 0;
			this.gpuSamples = 0;
			this.lastTimingLog = now;
		}
	}

	private static void globalBarrier(MemoryStack stack, VkCommandBuffer cb, int srcStage, int dstStage, int srcAccess, int dstAccess) {
		VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
		vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
	}

	private static float smooth(float e0, float e1, float x) {
		float t = Math.clamp((x - e0) / (e1 - e0), 0f, 1f);
		return t * t * (3f - 2f * t);
	}

	@Override
	public void close() {
		vkDeviceWaitIdle(this.dev);
		if (this.out != null) this.out.free();
		if (this.mask != null) this.mask.free();
		if (this.ao != null) this.ao.free();
		if (this.bloomA != null) this.bloomA.free();
		if (this.bloomB != null) this.bloomB.free();
		if (this.glassImg != null) this.glassImg.free();
		for (GpuAlloc.Img im : new GpuAlloc.Img[] {this.surfDepth, this.surfColor, this.motionDepth}) if (im != null) im.free();
		if (this.opaque != null) this.opaque.destroyBuffers();
		this.entities.close();
		this.dummyHeights.free();
		this.zeroTable.free();
		if (this.pbrN != null) this.pbrN.free();
		if (this.pbrS != null) this.pbrS.free();
		if (this.pbrUpload != null) this.pbrUpload.free();
		vkDestroySampler(this.dev, this.sampler, null);
		vkDestroyQueryPool(this.dev, this.queryPool, null);
		destroyPipelines();
		vkDestroyPipelineLayout(this.dev, this.pipeLayout, null);
		vkDestroyDescriptorPool(this.dev, this.dsPool, null);
		vkDestroyDescriptorSetLayout(this.dev, this.dsLayout, null);
		this.alloc.close();
	}

}
