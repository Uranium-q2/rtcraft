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
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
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
	/** 0 = normal, 1 = shadow mask, 2 = normals, 3 = shadow strength (daylight x sky exposure). */
	private static volatile int debug = Integer.getInteger("rtcraft.debug", 0);

	private static final int PUSH_BYTES = 144;
	private static final long START = System.nanoTime();

	public static void setEnabled(boolean on) { enabled = on; }
	public static void setDebugMode(int mode) { debug = mode; }

	private static final String COMMON = """
		#version 460
		#extension GL_EXT_ray_query : require
		layout(local_size_x = 8, local_size_y = 8) in;

		layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
		layout(set = 0, binding = 1) uniform sampler2D depthTex;
		layout(set = 0, binding = 2) uniform sampler2D colorTex;
		layout(set = 0, binding = 3, rgba8) uniform writeonly image2D outImg;
		layout(set = 0, binding = 4, std430) readonly buffer Heights { int top[]; } hm;
		layout(set = 0, binding = 5, rgba8) uniform image2D maskImg; // r: shadow, g: strength, ba: octahedral normal

		layout(push_constant) uniform Push {
			mat4 invViewProj; // clip -> camera-relative world
			vec4 cam;         // xyz: camera position relative to the TLAS origin
			vec4 light;       // xyz: direction towards the light, w: tan of the light's angular radius
			vec4 params;      // x: strength (daylight, rain), y: traced radius in blocks, z: debug mode, w: tint
			ivec4 info;       // x, y: size, z: rays per pixel, w: heightmap valid
			vec4 sky;         // rgb: sky colour, w: time in seconds
		} pc;

		vec3 viewPos(ivec2 p) {
			float d = texelFetch(depthTex, p, 0).r;
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
			vec4 w = pc.invViewProj * vec4(ndc, d, 1.0);
			return w.xyz / w.w;
		}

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
		""";

	private static final String TRACE = COMMON + """
		// interleaved gradient noise: stable per pixel, low discrepancy between neighbours
		float ign(vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }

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
			if (depth <= 0.0 || pc.params.x <= 0.0) { // reversed Z: 0 is the far plane / sky
				imageStore(maskImg, p, vec4(0.0, 0.0, 0.5, 0.5));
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
			if (m > 0.92) n = an.x == m ? vec3(sign(n.x), 0, 0) : an.y == m ? vec3(0, sign(n.y), 0) : vec3(0, 0, sign(n.z));

			vec3 rel = P + pc.cam.xyz;
			float R = pc.params.y;
			vec2 h = abs(rel.xz - 8.0);
			float fade = 1.0 - smoothstep(R - 24.0, R - 2.0, max(h.x, h.y));

			float sky = 1.0;
			if (pc.info.w != 0) {
				int N = int(R) * 2 + 16;
				vec3 hp = rel + n * 0.5; // sample the air column in front of walls and tree trunks
				ivec2 hc = ivec2(floor(hp.xz)) + int(R);
				if (all(greaterThanEqual(hc, ivec2(0))) && all(lessThan(hc, ivec2(N)))) {
					float top = float(hm.top[hc.y * N + hc.x]);
					sky = 1.0 - smoothstep(1.5, 6.0, top - hp.y);
				}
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
					rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0xFF, o, 0.0, dir, 320.0);
					while (rayQueryProceedEXT(q)) {}
					if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT) hits += 1.0;
				}
				shadow = hits / float(rays);
			}
			imageStore(maskImg, p, vec4(shadow, k, octEncode(n)));
		}
		""";

	private static final String RESOLVE = COMMON + """
		// Directional waves whose wavelengths divide 16 blocks, so the pattern stays put when the TLAS origin
		// (a section corner) moves. Returns the surface normal.
		vec3 waveNormal(vec2 x, float t) {
			const vec3 W[6] = vec3[](vec3(3, 1, 1.1), vec3(-2, 5, 0.8), vec3(7, -3, 1.7),
				vec3(-9, -11, 2.3), vec3(13, 6, 2.9), vec3(-17, 4, 3.4));
			vec2 g = vec2(0.0);
			for (int i = 0; i < 6; i++) {
				vec2 k = W[i].xy * (6.2831853 / 16.0);
				float slope = 0.05 / (1.0 + float(i) * 0.35);
				g += normalize(k) * cos(dot(k, x) + W[i].z * t) * slope;
			}
			return normalize(vec3(-g.x, 1.0, -g.y));
		}

		// Water does not write depth, so the depth buffer shows the bottom. If that point lies in a water column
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
			float surf = float(top) + 0.889;
			if (rel.y > surf + 0.16 || pc.cam.y <= surf + 0.02) return false; // above the water, or camera underwater
			vec3 V = normalize(P);
			if (V.y > -1e-4) return false;
			Pw = V * ((surf - pc.cam.y) / V.y);
			return true;
		}

		vec3 skyReflection(vec3 d) {
			vec3 s = pc.sky.rgb;
			vec3 horizon = mix(s, vec3(0.85, 0.9, 1.0), 0.45);
			return mix(horizon, s, smoothstep(0.0, 0.45, d.y));
		}

		vec3 waterShade(ivec2 p, vec3 base, vec3 P, vec3 rel, float shadow, float k) {
			vec3 V = normalize(P);
			float dist = length(P);
			// calm the waves with distance: fewer sparkles that alias into noise
			vec3 N = normalize(mix(vec3(0.0, 1.0, 0.0), waveNormal(rel.xz, pc.sky.w), 1.0 / (1.0 + dist * 0.025)));
			vec3 Rd = reflect(V, N);
			if (Rd.y < 0.02) Rd = normalize(vec3(Rd.x, 0.02, Rd.z));
			float cosT = clamp(dot(-V, N), 0.0, 1.0);
			float F = 0.02 + 0.98 * pow(1.0 - cosT, 5.0);

			vec3 refl = skyReflection(Rd);
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT, 0xFF, rel + vec3(0.0, 0.03, 0.0), 0.0, Rd, 160.0);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
				float t = rayQueryGetIntersectionTEXT(q, true);
				vec3 hp = P + Rd * t;
				vec4 clip = inverse(pc.invViewProj) * vec4(hp, 1.0);
				vec3 fallback = mix(vec3(0.10, 0.12, 0.09), pc.sky.rgb * 0.35, 0.5);
				refl = fallback;
				if (clip.w > 0.0) {
					vec3 ndc = clip.xyz / clip.w;
					vec2 uv = ndc.xy * 0.5 + 0.5;
					if (all(greaterThan(uv, vec2(0.0))) && all(lessThan(uv, vec2(1.0)))) {
						ivec2 sp = ivec2(uv * vec2(pc.info.xy));
						float sd = texelFetch(depthTex, sp, 0).r;
						// the reflected hit is visible on screen: reuse its shaded colour (RT-guided screen-space lookup)
						if (abs(sd - ndc.z) <= 0.06 * max(ndc.z, 1e-5)) refl = texelFetch(colorTex, sp, 0).rgb;
					}
				}
				refl = mix(refl, skyReflection(Rd), smoothstep(60.0, 160.0, t)); // distant hits fade into the sky
			}
			vec3 c = mix(base, refl, F * 0.95);
			float R = pc.params.y;
			vec2 h = abs(rel.xz - 8.0);
			float edge = 1.0 - smoothstep(R - 24.0, R - 2.0, max(h.x, h.y)); // fade out at the edge of the traced area
			// sun glint on the waves, blocked where the water is in shadow
			float sun = pow(max(dot(Rd, pc.light.xyz), 0.0), 700.0) * 8.0 + pow(max(dot(Rd, pc.light.xyz), 0.0), 60.0) * 0.25;
			c += sun * pc.params.x * (1.0 - shadow) * vec3(1.0, 0.93, 0.8);
			return mix(base, c, edge);
		}

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			ivec2 size = pc.info.xy;
			if (p.x >= size.x || p.y >= size.y) return;

			vec4 col = texelFetch(colorTex, p, 0);
			float d0 = texelFetch(depthTex, p, 0).r;
			int debug = int(pc.params.z);
			vec4 c = imageLoad(maskImg, p);
			float k = c.g;
			if (d0 <= 0.0) {
				imageStore(outImg, p, debug == 0 ? col : vec4(1.0));
				return;
			}
			vec3 n0 = octDecode(c.ba);
			vec3 P = viewPos(p);
			vec3 rel = P + pc.cam.xyz;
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
			if (k <= 0.001 && !water && debug == 0) {
				imageStore(outImg, p, col);
				return;
			}

			// joint bilateral blur: same depth (relative, reversed Z ~ 1/z) and same facing only,
			// so penumbrae get smooth while block edges stay sharp
			float sum = 0.0, wsum = 0.0;
			for (int y = -3; y <= 3; y++) {
				for (int x = -3; x <= 3; x++) {
					ivec2 q = p + ivec2(x, y);
					if (q.x < 0 || q.y < 0 || q.x >= size.x || q.y >= size.y) continue;
					float d = texelFetch(depthTex, q, 0).r;
					if (d <= 0.0) continue;
					vec4 mq = imageLoad(maskImg, q);
					float nd = max(dot(octDecode(mq.ba), n0), 0.0);
					float w = exp(-float(x * x + y * y) * 0.12) * exp(-abs(d - d0) / d0 * 25.0) * pow(nd, 16.0);
					sum += mq.r * w;
					wsum += w;
				}
			}
			float shadow = wsum > 1e-4 ? sum / wsum : c.r;

			if (debug == 1) { imageStore(outImg, p, vec4(vec3(1.0 - shadow * k), 1.0)); return; }
			if (debug == 2) { imageStore(outImg, p, vec4(n0 * 0.5 + 0.5, 1.0)); return; }
			if (debug == 3) { imageStore(outImg, p, vec4(vec3(k), 1.0)); return; }

			float s = shadow * k;
			float ndl = dot(n0, pc.light.xyz);
			// shadow: darker and bluish (only sky light remains); sunlight: a touch warmer on surfaces facing the sun
			vec3 shadowTint = vec3(0.40, 0.46, 0.62);
			vec3 litTint = vec3(1.09, 1.03, 0.93);
			float warm = pc.params.w * k * (1.0 - shadow) * clamp(ndl * 1.5, 0.0, 1.0);
			vec3 mul = mix(vec3(1.0), litTint, warm) * mix(vec3(1.0), shadowTint, s);
			vec3 result = col.rgb * mul;
			if (water) result = waterShade(p, result, Pw, Pw + pc.cam.xyz, shadow, k);
			imageStore(outImg, p, vec4(result, col.a));
		}
		""";

	private final VulkanDevice vd;
	private final VkDevice dev;
	private final GpuAlloc alloc;
	private final long dsLayout, dsPool, pipeLayout, tracePipeline, resolvePipeline, sampler;
	private final GpuAlloc.Buf dummyHeights;
	private GpuAlloc.Img out, mask;
	private boolean imagesFresh;
	private final Matrix4f projection = new Matrix4f();
	private boolean haveProjection;
	private boolean loggedFirstFrame;

	RtShadows(VulkanDevice vulkanDevice) {
		this.vd = vulkanDevice;
		this.dev = vulkanDevice.vkDevice();
		this.alloc = new GpuAlloc(this.dev);
		this.dummyHeights = this.alloc.create(16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		long t0 = System.nanoTime();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
			vkGetPhysicalDeviceProperties(this.dev.getPhysicalDevice(), props);
			if (props.limits().maxPushConstantsSize() < PUSH_BYTES) {
				throw new IllegalStateException("GPU allows only " + props.limits().maxPushConstantsSize() + " bytes of push constants");
			}

			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(6, stack);
			int[] types = {
				VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
				VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
				VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE};
			for (int i = 0; i < types.length; i++) {
				b.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			}
			check(vkCreateDescriptorSetLayout(this.dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, lb), "dsLayout");
			this.dsLayout = lb.get(0);

			int sets = 32;
			VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(4, stack);
			ps.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(sets);
			ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sets * 2);
			ps.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets * 2);
			ps.get(3).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(sets);
			check(vkCreateDescriptorPool(this.dev, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(sets).pPoolSizes(ps), null, lb), "dsPool");
			this.dsPool = lb.get(0);

			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(PUSH_BYTES);
			check(vkCreatePipelineLayout(this.dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			this.tracePipeline = createPipeline(stack, "rtcraft_shadow_trace.comp", TRACE);
			this.resolvePipeline = createPipeline(stack, "rtcraft_shadow_resolve.comp", RESOLVE);

			check(vkCreateSampler(this.dev, VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
			this.sampler = lb.get(0);
		}
		RTCraftClient.LOG.info("RT shadows ready ({} rays/pixel + edge-aware denoise, shaders built in {} ms){}", RAYS,
			String.format("%.1f", (System.nanoTime() - t0) / 1e6), enabled ? "" : " but DISABLED by -Drtcraft.noShadows");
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

	/** Records the shadow passes into the game's command stream. Called on the render thread after the level frame graph ran. */
	public void render(RenderTarget main, CameraRenderState cam, SkyRenderState sky) {
		if (!enabled || !RtConfig.enabled() || !this.haveProjection || IrisCheck.shaderPackInUse()) return;
		if (sky.skybox != DimensionType.Skybox.OVERWORLD) return;
		WorldAccel world = RtContext.world();
		if (world == null || world.tlas() == 0) return;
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
			strength = 0.35f * smooth(0.0f, 0.12f, light.y) * rain;
		}
		strength *= STRENGTH;
		if (strength <= 0.001f && debug == 0) return;

		if (this.out == null || this.out.width != w || this.out.height != h) {
			GpuAlloc.Img oldOut = this.out, oldMask = this.mask;
			if (oldOut != null) RtContext.defer(oldOut::free);
			if (oldMask != null) RtContext.defer(oldMask::free);
			this.out = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			this.mask = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT);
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
			VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(6, stack);
			wr.get(0).sType$Default().pNext(asWrite.address()).dstSet(set).dstBinding(0)
				.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			wr.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(depthView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(2).sType$Default().dstSet(set).dstBinding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(colorView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(3).sType$Default().dstSet(set).dstBinding(3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.out.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			GpuAlloc.Buf hb = heights != null ? heights : this.dummyHeights;
			wr.get(4).sType$Default().dstSet(set).dstBinding(4).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(hb.buffer).offset(0).range(VK_WHOLE_SIZE));
			wr.get(5).sType$Default().dstSet(set).dstBinding(5).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.mask.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			vkUpdateDescriptorSets(this.dev, wr, null);

			VkCommandBuffer cb = enc.allocateAndBeginTransientCommandBuffer();
			// level rendering (and the tick's TLAS build) -> our reads
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
			if (this.imagesFresh) {
				VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(2, stack);
				long[] imgs = {this.out.image, this.mask.image};
				for (int i = 0; i < 2; i++) {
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

			ByteBuffer push = stack.malloc(PUSH_BYTES);
			invViewProj.get(0, push);
			push.putFloat(64, (float) (cam.pos.x - world.originX()));
			push.putFloat(68, (float) (cam.pos.y - world.originY()));
			push.putFloat(72, (float) (cam.pos.z - world.originZ()));
			push.putFloat(76, RtConfig.water() ? 1f : 0f);
			push.putFloat(80, light.x).putFloat(84, light.y).putFloat(88, light.z).putFloat(92, SOFTNESS);
			push.putFloat(96, strength).putFloat(100, WorldAccel.radiusBlocks()).putFloat(104, debug).putFloat(108, TINT);
			push.putInt(112, w).putInt(116, h).putInt(120, RAYS).putInt(124, heights != null ? 1 : 0);
			push.putFloat(128, sky.skyColor.x()).putFloat(132, sky.skyColor.y()).putFloat(136, sky.skyColor.z());
			push.putFloat(140, (float) ((System.nanoTime() - START) / 1e9 % 3600.0));

			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(set), null);
			vkCmdPushConstants(cb, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
			int gx = (w + 7) / 8, gy = (h + 7) / 8;
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.tracePipeline);
			vkCmdDispatch(cb, gx, gy, 1);
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.resolvePipeline);
			vkCmdDispatch(cb, gx, gy, 1);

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
			check(vkEndCommandBuffer(cb), "vkEndCommandBuffer");
			enc.execute(cb);
		}
		if (!this.loggedFirstFrame) {
			this.loggedFirstFrame = true;
			RTCraftClient.LOG.info("RT shadows: first frame traced at {}x{}, light dir ({}, {}, {}), strength {}",
				w, h, String.format("%.2f", light.x), String.format("%.2f", light.y), String.format("%.2f", light.z), String.format("%.2f", strength));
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
		this.dummyHeights.free();
		vkDestroySampler(this.dev, this.sampler, null);
		vkDestroyPipeline(this.dev, this.tracePipeline, null);
		vkDestroyPipeline(this.dev, this.resolvePipeline, null);
		vkDestroyPipelineLayout(this.dev, this.pipeLayout, null);
		vkDestroyDescriptorPool(this.dev, this.dsPool, null);
		vkDestroyDescriptorSetLayout(this.dev, this.dsLayout, null);
		this.alloc.close();
	}

	/** Iris replaces the whole pipeline when a shader pack is on; stay out of its way. */
	static final class IrisCheck {
		private static final Method IN_USE;
		private static final Object API;

		static {
			Method m = null;
			Object api = null;
			try {
				Class<?> c = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
				api = c.getMethod("getInstance").invoke(null);
				m = c.getMethod("isShaderPackInUse");
			} catch (Throwable ignored) {
				// Iris not installed
			}
			IN_USE = m;
			API = api;
		}

		static boolean shaderPackInUse() {
			if (IN_USE == null) return false;
			try {
				return (boolean) IN_USE.invoke(API);
			} catch (Throwable t) {
				return false;
			}
		}
	}
}
