package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.VK10.*;

import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.rtcraft.client.RTCraftClient;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * Render scale: the level (terrain, entities, the RT passes, the hand) is drawn into a smaller target, then this
 * pass scales it up into the full-size main target before the GUI is drawn at full resolution.
 *
 * <p>The upscaler is a Catmull-Rom bicubic filter followed by contrast-adaptive sharpening (in the spirit of
 * FSR's RCAS). DLSS will plug in at the same spot.
 */
public final class RtUpscale implements AutoCloseable {
	private static final String SHADER = """
		#version 460
		layout(local_size_x = 8, local_size_y = 8) in;
		layout(set = 0, binding = 0) uniform sampler2D src;   // low-resolution level, linear filtering
		layout(set = 0, binding = 1, rgba8) uniform writeonly image2D dst;
		layout(push_constant) uniform Push {
			ivec4 size;   // xy: output size, zw: input size
			vec4 params;  // x: sharpness 0..1
		} pc;

		// Catmull-Rom with 9 bilinear taps (Jimenez)
		vec3 bicubic(vec2 uv) {
			vec2 texSize = vec2(pc.size.zw);
			vec2 sp = uv * texSize;
			vec2 tc = floor(sp - 0.5) + 0.5;
			vec2 f = sp - tc;
			vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
			vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
			vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
			vec2 w3 = f * f * (-0.5 + 0.5 * f);
			vec2 w12 = w1 + w2;
			vec2 o12 = w2 / w12;
			vec2 t0 = (tc - 1.0) / texSize, t3 = (tc + 2.0) / texSize, t12 = (tc + o12) / texSize;
			vec3 c = vec3(0.0);
			c += texture(src, vec2(t0.x, t0.y)).rgb * w0.x * w0.y;
			c += texture(src, vec2(t12.x, t0.y)).rgb * w12.x * w0.y;
			c += texture(src, vec2(t3.x, t0.y)).rgb * w3.x * w0.y;
			c += texture(src, vec2(t0.x, t12.y)).rgb * w0.x * w12.y;
			c += texture(src, vec2(t12.x, t12.y)).rgb * w12.x * w12.y;
			c += texture(src, vec2(t3.x, t12.y)).rgb * w3.x * w12.y;
			c += texture(src, vec2(t0.x, t3.y)).rgb * w0.x * w3.y;
			c += texture(src, vec2(t12.x, t3.y)).rgb * w12.x * w3.y;
			c += texture(src, vec2(t3.x, t3.y)).rgb * w3.x * w3.y;
			return c;
		}

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			if (p.x >= pc.size.x || p.y >= pc.size.y) return;
			vec2 uv = (vec2(p) + 0.5) / vec2(pc.size.xy);
			vec3 c = clamp(bicubic(uv), 0.0, 1.0);

			// contrast-adaptive sharpening against the input-resolution neighbourhood
			vec2 px = 1.0 / vec2(pc.size.zw);
			vec3 n = texture(src, uv + vec2(0.0, -px.y)).rgb;
			vec3 s = texture(src, uv + vec2(0.0, px.y)).rgb;
			vec3 e = texture(src, uv + vec2(px.x, 0.0)).rgb;
			vec3 w = texture(src, uv + vec2(-px.x, 0.0)).rgb;
			vec3 mn = min(c, min(min(n, s), min(e, w)));
			vec3 mx = max(c, max(max(n, s), max(e, w)));
			vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, 1e-4), 0.0, 1.0);
			float k = -0.125 * pc.params.x * sqrt(dot(amp, vec3(1.0 / 3.0)));
			vec3 sharp = (c + k * (n + s + e + w)) / (1.0 + 4.0 * k);
			imageStore(dst, p, vec4(clamp(sharp, mn, mx), 1.0));
		}
		""";

	private static RtUpscale instance;
	private static boolean failed;

	/** The shared upscaler, created on first use; null if it could not be created. */
	public static RtUpscale get() {
		if (instance == null && !failed) {
			VulkanDevice d = RtContext.device();
			if (d == null) return null;
			try {
				instance = new RtUpscale(d);
			} catch (Throwable t) {
				failed = true;
				RTCraftClient.LOG.error("RTCraft upscaler could not be created, render scale disabled", t);
			}
		}
		return instance;
	}

	private final VulkanDevice vd;
	private final VkDevice dev;
	private final GpuAlloc alloc;
	private final long dsLayout, dsPool, pipeLayout, pipeline, sampler;
	private GpuAlloc.Img out;
	private boolean outFresh;
	private MainTarget low;

	private RtUpscale(VulkanDevice vulkanDevice) {
		this.vd = vulkanDevice;
		this.dev = vulkanDevice.vkDevice();
		this.alloc = new GpuAlloc(this.dev);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, stack);
			b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			check(vkCreateDescriptorSetLayout(this.dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, lb), "dsLayout");
			this.dsLayout = lb.get(0);
			int sets = 16;
			VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, stack);
			ps.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(sets);
			ps.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets);
			check(vkCreateDescriptorPool(this.dev, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT).maxSets(sets).pPoolSizes(ps), null, lb), "dsPool");
			this.dsPool = lb.get(0);
			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(32);
			check(vkCreatePipelineLayout(this.dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			ByteBuffer spirv = ShaderCompiler.compileCompute("rtcraft_upscale.comp", SHADER);
			try {
				check(vkCreateShaderModule(this.dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, lb), "module");
				long module = lb.get(0);
				VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
				cpci.get(0).sType$Default().layout(this.pipeLayout);
				cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
				check(vkCreateComputePipelines(this.dev, VK_NULL_HANDLE, cpci, null, lb), "upscale pipeline");
				vkDestroyShaderModule(this.dev, module, null);
				this.pipeline = lb.get(0);
			} finally {
				MemoryUtil.memFree(spirv);
			}
			check(vkCreateSampler(this.dev, VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_LINEAR).minFilter(VK_FILTER_LINEAR).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "sampler");
			this.sampler = lb.get(0);
		}
		RTCraftClient.LOG.info("RTCraft upscaler ready (bicubic + contrast-adaptive sharpening)");
	}

	/** The small target the level is drawn into this frame (created or resized as needed). */
	public RenderTarget lowTarget(int fullW, int fullH, float scale) {
		int w = Math.max(64, Math.round(fullW * scale)), h = Math.max(64, Math.round(fullH * scale));
		if (this.low == null) {
			this.low = new MainTarget(w, h);
		} else if (this.low.width != w || this.low.height != h) {
			this.low.resize(w, h);
		}
		return this.low;
	}

	/** Scales the low target's colour up into {@code full}'s colour texture. */
	public void upscale(RenderTarget lowTarget, RenderTarget full, float sharpness) {
		if (!(lowTarget.getColorTextureView() instanceof VulkanGpuTextureView srcView)
			|| !(full.getColorTexture() instanceof VulkanGpuTexture dstTex)) return;
		int w = full.width, h = full.height;
		if (this.out == null || this.out.width != w || this.out.height != h) {
			GpuAlloc.Img old = this.out;
			if (old != null) RtContext.defer(old::free);
			this.out = this.alloc.createImage(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			this.outFresh = true;
		}
		VulkanCommandEncoder enc = this.vd.createCommandEncoder();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			if (vkAllocateDescriptorSets(this.dev, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(this.dsPool).pSetLayouts(stack.longs(this.dsLayout)), lb) != VK_SUCCESS) return;
			long set = lb.get(0);
			long pool = this.dsPool;
			VkDevice d = this.dev;
			RtContext.defer(() -> vkFreeDescriptorSets(d, pool, set));
			VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(2, stack);
			wr.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.sampler).imageView(srcView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.out.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			vkUpdateDescriptorSets(this.dev, wr, null);

			VkCommandBuffer cb = enc.allocateAndBeginTransientCommandBuffer();
			barrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
			if (this.outFresh) {
				VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(1, stack);
				ib.get(0).sType$Default().srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
					.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
					.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(this.out.image);
				ib.get(0).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
				vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, ib);
				this.outFresh = false;
			}
			ByteBuffer push = stack.malloc(32);
			push.putInt(0, w).putInt(4, h).putInt(8, lowTarget.width).putInt(12, lowTarget.height);
			push.putFloat(16, sharpness).putFloat(20, 0f).putFloat(24, 0f).putFloat(28, 0f);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(set), null);
			vkCmdPushConstants(cb, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
			vkCmdDispatch(cb, (w + 7) / 8, (h + 7) / 8, 1);
			barrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
			VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
			region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
			region.extent().set(w, h, 1);
			vkCmdCopyImage(cb, this.out.image, VK_IMAGE_LAYOUT_GENERAL, dstTex.vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
			barrier(stack, cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
			check(vkEndCommandBuffer(cb), "vkEndCommandBuffer");
			enc.execute(cb);
		}
	}

	private static void barrier(MemoryStack stack, VkCommandBuffer cb, int srcStage, int dstStage, int srcAccess, int dstAccess) {
		VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
		vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
	}

	@Override
	public void close() {
		vkDeviceWaitIdle(this.dev);
		if (this.out != null) this.out.free();
		if (this.low != null) this.low.destroyBuffers();
		vkDestroySampler(this.dev, this.sampler, null);
		vkDestroyPipeline(this.dev, this.pipeline, null);
		vkDestroyPipelineLayout(this.dev, this.pipeLayout, null);
		vkDestroyDescriptorPool(this.dev, this.dsPool, null);
		vkDestroyDescriptorSetLayout(this.dev, this.dsLayout, null);
		this.alloc.close();
	}
}
