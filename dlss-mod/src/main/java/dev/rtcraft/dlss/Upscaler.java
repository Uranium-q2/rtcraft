package dev.rtcraft.dlss;

import static org.lwjgl.vulkan.VK10.*;

import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Vector2f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * DLSS for the level: the level is drawn into a smaller target with a jittered projection (Halton 2,3), a compute
 * pass writes camera motion vectors from depth, and DLSS rebuilds the full-resolution image, which is copied into
 * the real main target before the GUI is drawn. Same technique as RTCraft's built-in DLSS, without ray tracing.
 */
public final class Upscaler implements AutoCloseable {
	private static final String MV_SHADER = """
		#version 460
		layout(local_size_x = 8, local_size_y = 8) in;
		layout(set = 0, binding = 0) uniform sampler2D depthTex;
		layout(set = 0, binding = 1, rg16f) uniform writeonly image2D mvOut;
		layout(push_constant) uniform Push {
			mat4 invCur;  // jittered clip -> camera-relative world, this frame
			mat4 prevVP;  // camera-relative world (this frame's camera) -> unjittered clip of the previous frame
			mat4 curVP;   // camera-relative world -> unjittered clip, this frame
			ivec4 size;   // xy: render size
		} pc;

		void main() {
			ivec2 p = ivec2(gl_GlobalInvocationID.xy);
			if (p.x >= pc.size.x || p.y >= pc.size.y) return;
			float d = max(texelFetch(depthTex, p, 0).r, 1e-6); // reversed Z: 0 is the sky, keep it finite
			vec2 ndc = (vec2(p) + 0.5) / vec2(pc.size.xy) * 2.0 - 1.0;
			vec4 w = pc.invCur * vec4(ndc, d, 1.0);
			vec3 pos = w.xyz / w.w;
			vec2 mv = vec2(0.0);
			// very close pixels are the hand / held item, which moves with the camera
			if (length(pos) > 0.5) {
				vec4 c = pc.curVP * vec4(pos, 1.0);
				vec4 q = pc.prevVP * vec4(pos, 1.0);
				if (q.w > 1e-5 && c.w > 1e-5) mv = (q.xy / q.w - c.xy / c.w) * 0.5 * vec2(pc.size.xy);
			}
			imageStore(mvOut, p, vec4(mv, 0.0, 0.0));
		}
		""";

	// ---- per-frame state shared with the mixins (render thread only) ----
	private static VulkanDevice device;
	private static boolean dlssFrame;
	private static int dlssW, dlssH;
	private static final Vector2f jitter = new Vector2f();
	private static int jitterIndex;
	private static final Matrix4f projUnjittered = new Matrix4f();
	private static boolean haveProj;
	private static final Matrix4f viewRot = new Matrix4f();
	private static double camX, camY, camZ;
	private static boolean haveCam;
	private static Upscaler instance;
	private static boolean failed;

	public static void setDevice(VulkanDevice d) {
		device = d;
	}

	private static float halton(int i, int base) {
		float f = 1f, r = 0f;
		while (i > 0) {
			f /= base;
			r += f * (i % base);
			i /= base;
		}
		return r;
	}

	/** Called before the level is drawn: whether DLSS runs this frame, and at which render size. */
	public static boolean beginFrame(int fullW, int fullH) {
		dlssFrame = false;
		haveProj = false;
		haveCam = false;
		Dlss.Mode mode = DlssConfig.mode();
		if (failed || mode == Dlss.Mode.OFF || !Dlss.ready() || fullW <= 0) return false;
		int[] size = Dlss.optimal(fullW, fullH, mode);
		if (size == null) return false;
		dlssW = size[0];
		dlssH = size[1];
		float ratio = (float) fullW / dlssW;
		int phases = Math.max(8, Math.round(8f * ratio * ratio));
		jitterIndex = (jitterIndex + 1) % phases;
		jitter.set(halton(jitterIndex + 1, 2) - 0.5f, halton(jitterIndex + 1, 3) - 0.5f);
		dlssFrame = true;
		return true;
	}

	public static int width() {
		return dlssW;
	}

	public static int height() {
		return dlssH;
	}

	/** The projection to use for the level: jittered by a sub-pixel offset while DLSS runs. */
	public static Matrix4f jitterProjection(Matrix4f projection) {
		if (!dlssFrame) return projection;
		projUnjittered.set(projection);
		haveProj = true;
		float kx = 2f * jitter.x / dlssW, ky = 2f * jitter.y / dlssH;
		Matrix4f m = new Matrix4f(projection);
		m.m00(m.m00() + kx * m.m03()).m10(m.m10() + kx * m.m13()).m20(m.m20() + kx * m.m23()).m30(m.m30() + kx * m.m33());
		m.m01(m.m01() + ky * m.m03()).m11(m.m11() + ky * m.m13()).m21(m.m21() + ky * m.m23()).m31(m.m31() + ky * m.m33());
		return m;
	}

	public static void captureCamera(CameraRenderState cam) {
		viewRot.set(cam.viewRotationMatrix);
		camX = cam.pos.x;
		camY = cam.pos.y;
		camZ = cam.pos.z;
		haveCam = true;
	}

	public static Upscaler get() {
		if (instance == null && !failed && device != null) {
			try {
				instance = new Upscaler(device);
			} catch (Throwable t) {
				failed = true;
				DlssClient.LOG.error("DLSS upscaler could not be created, DLSS disabled", t);
			}
		}
		return instance;
	}

	/** A 2D device-local image with one view, allocated straight from Vulkan (only two of them exist). */
	private final class Img {
		final long image, memory, view;
		final int width, height;

		Img(int width, int height, int format, int usage) {
			this.width = width;
			this.height = height;
			try (MemoryStack stack = MemoryStack.stackPush()) {
				VkImageCreateInfo ici = VkImageCreateInfo.calloc(stack).sType$Default().imageType(VK_IMAGE_TYPE_2D).format(format)
					.mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL).usage(usage)
					.sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
				ici.extent().set(width, height, 1);
				LongBuffer lb = stack.mallocLong(1);
				check(vkCreateImage(dev, ici, null, lb), "vkCreateImage");
				this.image = lb.get(0);
				VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
				vkGetImageMemoryRequirements(dev, this.image, req);
				VkPhysicalDeviceMemoryProperties props = VkPhysicalDeviceMemoryProperties.calloc(stack);
				vkGetPhysicalDeviceMemoryProperties(dev.getPhysicalDevice(), props);
				int type = -1;
				for (int i = 0; i < props.memoryTypeCount(); i++) {
					if ((req.memoryTypeBits() & (1 << i)) != 0
						&& (props.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
						type = i;
						break;
					}
				}
				if (type < 0) throw new IllegalStateException("no device-local memory type for the DLSS images");
				check(vkAllocateMemory(dev, VkMemoryAllocateInfo.calloc(stack).sType$Default().allocationSize(req.size())
					.memoryTypeIndex(type), null, lb), "vkAllocateMemory");
				this.memory = lb.get(0);
				check(vkBindImageMemory(dev, this.image, this.memory, 0), "vkBindImageMemory");
				VkImageViewCreateInfo vci = VkImageViewCreateInfo.calloc(stack).sType$Default().image(this.image)
					.viewType(VK_IMAGE_VIEW_TYPE_2D).format(format);
				vci.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
				check(vkCreateImageView(dev, vci, null, lb), "vkCreateImageView");
				this.view = lb.get(0);
			}
		}

		void free() {
			vkDestroyImageView(dev, this.view, null);
			vkDestroyImage(dev, this.image, null);
			vkFreeMemory(dev, this.memory, null);
		}
	}

	private final VulkanDevice vd;
	private final VkDevice dev;
	private final long dsLayout, dsPool, pipeLayout, mvPipeline, pointSampler;
	private Img out, mv;
	private boolean fresh;
	private int featW, featH, featOutW, featOutH;
	private Dlss.Mode featMode;
	private final Matrix4f prevVP = new Matrix4f();
	private double prevX, prevY, prevZ;
	private boolean havePrev;
	private long lastNanos;
	private MainTarget low;

	private Upscaler(VulkanDevice vulkanDevice) {
		this.vd = vulkanDevice;
		this.dev = vulkanDevice.vkDevice();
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
			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(208);
			check(vkCreatePipelineLayout(this.dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			ByteBuffer spirv = ShaderCompiler.compileCompute("rtcraft_dlss_motion.comp", MV_SHADER);
			try {
				check(vkCreateShaderModule(this.dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, lb), "module");
				long module = lb.get(0);
				VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
				cpci.get(0).sType$Default().layout(this.pipeLayout);
				cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
				check(vkCreateComputePipelines(this.dev, VK_NULL_HANDLE, cpci, null, lb), "motion pipeline");
				vkDestroyShaderModule(this.dev, module, null);
				this.mvPipeline = lb.get(0);
			} finally {
				MemoryUtil.memFree(spirv);
			}
			check(vkCreateSampler(this.dev, VkSamplerCreateInfo.calloc(stack).sType$Default()
				.magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
				.addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0f), null, lb), "point sampler");
			this.pointSampler = lb.get(0);
		}
	}

	/** The small target the level is drawn into this frame. */
	public RenderTarget lowTarget(int w, int h) {
		if (this.low == null) {
			this.low = new MainTarget(w, h);
		} else if (this.low.width != w || this.low.height != h) {
			this.low.resize(w, h);
		}
		return this.low;
	}

	private void defer(Runnable r) {
		this.vd.createCommandEncoder().queueForDestroy(r::run);
	}

	/** Runs DLSS from the low target into {@code full}. Returns false if it could not run this frame. */
	public boolean evaluate(RenderTarget lowTarget, RenderTarget full) {
		if (!dlssFrame || !haveProj || !haveCam) return false;
		if (!(lowTarget.getColorTexture() instanceof VulkanGpuTexture srcTex)
			|| !(lowTarget.getColorTextureView() instanceof VulkanGpuTextureView srcView)
			|| !(lowTarget.getDepthTexture() instanceof VulkanGpuTexture depthTex)
			|| !(lowTarget.getDepthTextureView() instanceof VulkanGpuTextureView depthView)
			|| !(full.getColorTexture() instanceof VulkanGpuTexture dstTex)) return false;
		int rw = lowTarget.width, rh = lowTarget.height, w = full.width, h = full.height;
		Dlss.Mode mode = DlssConfig.mode();
		if (this.out == null || this.out.width != w || this.out.height != h) {
			Img old = this.out;
			if (old != null) defer(old::free);
			this.out = new Img(w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
			this.fresh = true;
		}
		if (this.mv == null || this.mv.width != rw || this.mv.height != rh) {
			Img old = this.mv;
			if (old != null) defer(old::free);
			this.mv = new Img(rw, rh, VK_FORMAT_R16G16_SFLOAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
			this.fresh = true;
		}

		Matrix4f curVP = new Matrix4f(projUnjittered).mul(viewRot);
		Matrix4f invCur = jitterProjection(new Matrix4f(projUnjittered)).mul(viewRot).invert();
		double dx = camX - this.prevX, dy = camY - this.prevY, dz = camZ - this.prevZ;
		boolean reset = !this.havePrev || dx * dx + dy * dy + dz * dz > 64.0;
		Matrix4f prev = this.havePrev ? new Matrix4f(this.prevVP).translate((float) dx, (float) dy, (float) dz) : new Matrix4f(curVP);
		long now = System.nanoTime();
		float frameMs = this.lastNanos == 0 ? 16.6f : Math.min(250f, (now - this.lastNanos) / 1e6f);
		this.lastNanos = now;

		VulkanCommandEncoder enc = this.vd.createCommandEncoder();
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			if (vkAllocateDescriptorSets(this.dev, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(this.dsPool).pSetLayouts(stack.longs(this.dsLayout)), lb) != VK_SUCCESS) return false;
			long set = lb.get(0);
			long pool = this.dsPool;
			VkDevice d = this.dev;
			defer(() -> vkFreeDescriptorSets(d, pool, set));
			VkWriteDescriptorSet.Buffer wr = VkWriteDescriptorSet.calloc(2, stack);
			wr.get(0).sType$Default().dstSet(set).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).sampler(this.pointSampler).imageView(depthView.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			wr.get(1).sType$Default().dstSet(set).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1)
				.pImageInfo(VkDescriptorImageInfo.calloc(1, stack).imageView(this.mv.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL));
			vkUpdateDescriptorSets(this.dev, wr, null);

			VkCommandBuffer cb = enc.allocateAndBeginTransientCommandBuffer();
			barrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
			if (this.fresh) {
				VkImageMemoryBarrier.Buffer ib = VkImageMemoryBarrier.calloc(2, stack);
				long[] imgs = {this.out.image, this.mv.image};
				for (int i = 0; i < 2; i++) {
					ib.get(i).sType$Default().srcAccessMask(0).dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
						.oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
						.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(imgs[i]);
					ib.get(i).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
				}
				vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, ib);
				this.fresh = false;
			}

			ByteBuffer push = stack.malloc(208);
			invCur.get(0, push);
			prev.get(64, push);
			curVP.get(128, push);
			push.putInt(192, rw).putInt(196, rh).putInt(200, 0).putInt(204, 0);
			vkCmdBindPipeline(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.mvPipeline);
			vkCmdBindDescriptorSets(cb, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(set), null);
			vkCmdPushConstants(cb, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
			vkCmdDispatch(cb, (rw + 7) / 8, (rh + 7) / 8, 1);
			barrier(stack, cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
				VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);

			if (this.featW != rw || this.featH != rh || this.featOutW != w || this.featOutH != h || this.featMode != mode) {
				final int flagMvLowRes = 1 << 1, flagDepthInverted = 1 << 3;
				int r = Dlss.create(cb.address(), rw, rh, w, h, mode, flagMvLowRes | flagDepthInverted);
				if (r != 0) {
					vkEndCommandBuffer(cb);
					enc.execute(cb);
					fail(String.format("could not create the DLSS feature (0x%08X)", r));
					return false;
				}
				this.featW = rw;
				this.featH = rh;
				this.featOutW = w;
				this.featOutH = h;
				this.featMode = mode;
				reset = true;
				DlssClient.LOG.info("DLSS {} running: {}x{} -> {}x{}", mode.key, rw, rh, w, h);
			}

			int r = Dlss.evaluate(cb.address(),
				srcTex.vkImage(), srcView.vkImageView(), VulkanConst.toVk(srcTex.getFormat()),
				depthTex.vkImage(), depthView.vkImageView(), VulkanConst.toVk(depthTex.getFormat()),
				this.mv.image, this.mv.view, VK_FORMAT_R16G16_SFLOAT,
				this.out.image, this.out.view, VK_FORMAT_R8G8B8A8_UNORM,
				rw, rh, w, h, jitter.x, jitter.y, 1f, 1f, reset, frameMs);
			if (r != 0) {
				vkEndCommandBuffer(cb);
				enc.execute(cb);
				fail(String.format("DLSS evaluation failed (0x%08X)", r));
				return false;
			}
			barrier(stack, cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
				VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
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
		this.prevVP.set(curVP);
		this.prevX = camX;
		this.prevY = camY;
		this.prevZ = camZ;
		this.havePrev = true;
		return true;
	}

	private static void fail(String why) {
		failed = true;
		DlssClient.LOG.error("DLSS: {}; DLSS is off for this session", why);
	}

	/** Called when DLSS was not used this frame, so the next DLSS frame starts without history. */
	public void dropHistory() {
		this.havePrev = false;
	}

	private static void barrier(MemoryStack stack, VkCommandBuffer cb, int srcStage, int dstStage, int srcAccess, int dstAccess) {
		VkMemoryBarrier.Buffer mb = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(srcAccess).dstAccessMask(dstAccess);
		vkCmdPipelineBarrier(cb, srcStage, dstStage, 0, mb, null, null);
	}

	private static void check(int r, String what) {
		if (r != VK_SUCCESS) throw new IllegalStateException(what + " failed: " + r);
	}

	@Override
	public void close() {
		vkDeviceWaitIdle(this.dev);
		if (this.out != null) this.out.free();
		if (this.mv != null) this.mv.free();
		if (this.low != null) this.low.destroyBuffers();
		Dlss.release();
		vkDestroySampler(this.dev, this.pointSampler, null);
		vkDestroyPipeline(this.dev, this.mvPipeline, null);
		vkDestroyPipelineLayout(this.dev, this.pipeLayout, null);
		vkDestroyDescriptorPool(this.dev, this.dsPool, null);
		vkDestroyDescriptorSetLayout(this.dev, this.dsLayout, null);
	}

	/** Releases everything before the device goes away. */
	public static void shutdown() {
		if (instance != null) {
			instance.close();
			instance = null;
		}
	}
}
