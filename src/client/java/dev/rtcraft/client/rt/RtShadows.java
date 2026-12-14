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
 * <p>A compute shader reconstructs each pixel's world position from the depth buffer, estimates its normal
 * from neighbouring depths, and traces a few rays inside the sun's disc against the world TLAS. The result
 * darkens and cools shadowed surfaces and slightly warms lit ones. Pixels below the sky-exposure heightmap
 * (caves, indoors) are left alone, because vanilla sky light already darkens them and torch light must not
 * be shadowed by the sun.
 */
public final class RtShadows implements AutoCloseable {
	private static volatile boolean enabled = !Boolean.getBoolean("rtcraft.noShadows");
	private static final int RAYS = Math.max(1, Integer.getInteger("rtcraft.shadowRays", 4));
	private static final float STRENGTH = Float.parseFloat(System.getProperty("rtcraft.shadowStrength", "1.0"));
	private static final float SOFTNESS = Float.parseFloat(System.getProperty("rtcraft.shadowSoftness", "0.035"));
	private static final float TINT = Float.parseFloat(System.getProperty("rtcraft.tint", "1.0"));
	/** 0 = normal, 1 = shadow mask, 2 = normals, 3 = sky exposure. */
	private static volatile int debug = Integer.getInteger("rtcraft.debug", 0);

	public static void setEnabled(boolean on) { enabled = on; }
	public static void setDebugMode(int mode) { debug = mode; }

	private static final String SHADER = """
		#version 460
		#extension GL_EXT_ray_query : require
		layout(local_size_x = 8, local_size_y = 8) in;

		layout(set = 0, binding = 0) uniform accelerationStructureEXT tlas;
		layout(set = 0, binding = 1) uniform sampler2D depthTex;
		layout(set = 0, binding = 2) uniform sampler2D colorTex;
		layout(set = 0, binding = 3, rgba8) uniform writeonly image2D outImg;
		layout(set = 0, binding = 4, std430) readonly buffer Heights { int top[]; } hm;

		layout(push_constant) uniform Push {
			mat4 invViewProj; // clip -> camera-relative world
			vec4 cam;         // xyz: camera position relative to the TLAS origin
			vec4 light;       // xyz: direction towards the light, w: tan of the light's angular radius
			vec4 params;      // x: strength (daylight, rain), y: traced radius in blocks, z: debug mode, w: tint
			ivec4 info;       // x, y: size, z: rays per pixel, w: heightmap valid
		} pc;

		vec3 viewPos(ivec2 p) {
			float d = texelFetch(depthTex, p, 0).r;
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.info.xy) * 2.0 - 1.0;
			vec4 w = pc.invViewProj * vec4(ndc, d, 1.0);
			return w.xyz / w.w;
		}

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

			vec4 col = texelFetch(colorTex, p, 0);
			float depth = texelFetch(depthTex, p, 0).r;
			if (depth <= 0.0 || pc.params.x <= 0.0) { // reversed Z: 0 is the far plane / sky
				imageStore(outImg, p, col);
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
			vec3 L = pc.light.xyz;
			float ndl = dot(n, L);
			if (k > 0.001) {
				{
					// back faces trace too: a solid block shadows its own far side, while thin geometry that is
					// not in the TLAS (grass, flowers, entities) stays lit and keeps vanilla shading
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
			}

			int debug = int(pc.params.z);
			if (debug == 1) { imageStore(outImg, p, vec4(vec3(1.0 - shadow * k), 1.0)); return; }
			if (debug == 2) { imageStore(outImg, p, vec4(n * 0.5 + 0.5, 1.0)); return; }
			if (debug == 3) { imageStore(outImg, p, vec4(vec3(sky), 1.0)); return; }

			vec3 shadowTint = vec3(0.50, 0.56, 0.72);
			vec3 litTint = vec3(1.07, 1.03, 0.95);
			vec3 lit = mix(vec3(1.0), litTint, pc.params.w * k * (1.0 - shadow) * clamp(ndl * 2.0, 0.0, 1.0));
			vec3 mul = lit * mix(vec3(1.0), shadowTint, k * shadow);
			imageStore(outImg, p, vec4(col.rgb * mul, col.a));
		}
		""";

	private final VulkanDevice vd;
	private final VkDevice dev;
	private final GpuAlloc alloc;
	private final long dsLayout, dsPool, pipeLayout, pipeline, sampler;
	private final GpuAlloc.Buf dummyHeights;
	private GpuAlloc.Img out;
	private boolean outFresh;
	private final Matrix4f projection = new Matrix4f();
	private boolean haveProjection;
	private boolean loggedFirstFrame;

	RtShadows(VulkanDevice vulkanDevice) {
		this.vd = vulkanDevice;
		this.dev = vulkanDevice.vkDevice();
		this.alloc = new GpuAlloc(this.dev);
		this.dummyHeights = this.alloc.create(16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.UPLOAD, 16);
		long t0 = System.nanoTime();
		ByteBuffer spirv = ShaderCompiler.compileCompute("rtcraft_shadows.comp", SHADER);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			check(vkCreateShaderModule(this.dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, lb), "vkCreateShaderModule");
			long module = lb.get(0);

			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(5, stack);
			b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(4).binding(4).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			check(vkCreateDescriptorSetLayout(this.dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, lb), "dsLayout");
			this.dsLayout = lb.get(0);

			int sets = 32;
			VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(4, stack);
			ps.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(sets);
			ps.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sets * 2);
			ps.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets);
			ps.get(3).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(sets);
			check(vkCreateDescriptorPool(this.dev, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(sets).pPoolSizes(ps), null, lb), "dsPool");
			this.dsPool = lb.get(0);

			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(128);
			check(vkCreatePipelineLayout(this.dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
			cpci.get(0).sType$Default().layout(this.pipeLayout);
			cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
			check(vkCreateComputePipelines(this.dev, VK_NULL_HANDLE, cpci, null, lb), "pipeline");
			this.pipeline = lb.get(0);
			vkDestroyShaderModule(this.dev, module, null);

			check(vkCreateSampler(this.dev, VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
			this.sampler = lb.get(0);
		} finally {
			MemoryUtil.memFree(spirv);
		}
		RTCraftClient.LOG.info("RT shadows ready ({} rays/pixel, shader built in {} ms){}", RAYS,
			String.format("%.1f", (System.nanoTime() - t0) / 1e6), enabled ? "" : " but DISABLED by -Drtcraft.noShadows");
	}

	/** Projection used for the level this frame (with view bobbing), captured from GameRenderer. */
	public void setProjection(Matrix4f m) {
		this.projection.set(m);
		this.haveProjection = true;
	}

	/** Records the shadow pass into the game's command stream. Called on the render thread after the level frame graph ran. */
	public void render(RenderTarget main, CameraRenderState cam, SkyRenderState sky) {
		if (!enabled || !this.haveProjection || IrisCheck.shaderPackInUse()) return;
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
			GpuAlloc.Img old = this.out;
			if (old != null) RtContext.defer(old::free);
			this.out = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			this.outFresh = true;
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
			VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(5, stack);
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
			vkUpdateDescriptorSets(this.dev, wr, null);

			VkCommandBuffer cb = enc.allocateAndBeginTransientCommandBuffer();
			// level rendering (and the tick's TLAS build) -> our reads
			globalBarrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
			if (this.outFresh) {
				VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
					.srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
					.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
					.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
					.image(this.out.image);
				ib.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
				vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
				this.outFresh = false;
			}

			ByteBuffer push = stack.malloc(128);
			invViewProj.get(0, push);
			push.putFloat(64, (float) (cam.pos.x - world.originX()));
			push.putFloat(68, (float) (cam.pos.y - world.originY()));
			push.putFloat(72, (float) (cam.pos.z - world.originZ()));
			push.putFloat(76, 0f);
			push.putFloat(80, light.x).putFloat(84, light.y).putFloat(88, light.z).putFloat(92, SOFTNESS);
			push.putFloat(96, strength).putFloat(100, WorldAccel.radiusBlocks()).putFloat(104, debug).putFloat(108, TINT);
			push.putInt(112, w).putInt(116, h).putInt(120, RAYS).putInt(124, heights != null ? 1 : 0);

			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(set), null);
			vkCmdPushConstants(cb, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
			vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);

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
		this.dummyHeights.free();
		vkDestroySampler(this.dev, this.sampler, null);
		vkDestroyPipeline(this.dev, this.pipeline, null);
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
