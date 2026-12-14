package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/** Debug probe: traces one ray (origin + direction) against the world TLAS and reads back the hit distance. */
final class RtProbe implements AutoCloseable {
	private static final String SHADER = """
		#version 460
		#extension GL_EXT_ray_query : require
		layout(local_size_x = 1) in;
		layout(binding = 0) uniform accelerationStructureEXT tlas;
		layout(binding = 1, std430) buffer Result { float t; uint instance; } result;
		layout(push_constant) uniform Push { vec4 origin; vec4 dir; } pc;

		void main() {
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0xFF,
				pc.origin.xyz, 0.0, pc.dir.xyz, pc.dir.w);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {
				result.t = rayQueryGetIntersectionTEXT(q, true);
				result.instance = uint(rayQueryGetIntersectionInstanceIdEXT(q, true));
			} else {
				result.t = -1.0;
				result.instance = 0xFFFFFFFFu;
			}
		}
		""";

	private final VkDevice dev;
	private final long dsLayout, dsPool, descriptorSet, pipeLayout, pipeline;
	final GpuAlloc.Buf out;

	RtProbe(VkDevice dev, GpuAlloc alloc) {
		this.dev = dev;
		this.out = alloc.create(16, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, GpuAlloc.Kind.READBACK, 16);
		ByteBuffer spirv = ShaderCompiler.compileCompute("rtcraft_probe.comp", SHADER);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);
			check(vkCreateShaderModule(dev, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv), null, lb), "vkCreateShaderModule");
			long module = lb.get(0);

			VkDescriptorSetLayoutBinding.Buffer b = VkDescriptorSetLayoutBinding.calloc(2, stack);
			b.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			b.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			check(vkCreateDescriptorSetLayout(dev, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(b), null, lb), "dsLayout");
			this.dsLayout = lb.get(0);

			VkDescriptorPoolSize.Buffer ps = VkDescriptorPoolSize.calloc(2, stack);
			ps.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			ps.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
			check(vkCreateDescriptorPool(dev, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1).pPoolSizes(ps), null, lb), "dsPool");
			this.dsPool = lb.get(0);
			check(vkAllocateDescriptorSets(dev, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(this.dsPool).pSetLayouts(stack.longs(this.dsLayout)), lb), "allocDs");
			this.descriptorSet = lb.get(0);

			VkPushConstantRange.Buffer pcr = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(32);
			check(vkCreatePipelineLayout(dev, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
				.pSetLayouts(stack.longs(this.dsLayout)).pPushConstantRanges(pcr), null, lb), "pipeLayout");
			this.pipeLayout = lb.get(0);

			VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
			cpci.get(0).sType$Default().layout(this.pipeLayout);
			cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
			check(vkCreateComputePipelines(dev, VK_NULL_HANDLE, cpci, null, lb), "pipeline");
			this.pipeline = lb.get(0);
			vkDestroyShaderModule(dev, module, null);
		} finally {
			MemoryUtil.memFree(spirv);
		}
	}

	/** Records the probe. Must run after the TLAS build barrier, in the same command buffer. */
	void record(VkCommandBuffer cmd, long tlas, float ox, float oy, float oz, float dx, float dy, float dz, float tMax) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
				.sType$Default().pAccelerationStructures(stack.longs(tlas));
			VkWriteDescriptorSet.Buffer w = VkWriteDescriptorSet.calloc(2, stack);
			w.get(0).sType$Default().pNext(asWrite.address()).dstSet(this.descriptorSet).dstBinding(0)
				.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			w.get(1).sType$Default().dstSet(this.descriptorSet).dstBinding(1)
				.descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1)
				.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(this.out.buffer).offset(0).range(VK_WHOLE_SIZE));
			vkUpdateDescriptorSets(this.dev, w, null);

			vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeline);
			vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, this.pipeLayout, 0, stack.longs(this.descriptorSet), null);
			vkCmdPushConstants(cmd, this.pipeLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.floats(ox, oy, oz, 0f, dx, dy, dz, tMax));
			vkCmdDispatch(cmd, 1, 1, 1);
			VkMemoryBarrier.Buffer toHost = VkMemoryBarrier.calloc(1, stack).sType$Default()
				.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT);
			vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, toHost, null, null);
		}
	}

	float resultT() {
		this.out.invalidate();
		return MemoryUtil.memGetFloat(this.out.mapped);
	}

	@Override
	public void close() {
		vkDestroyPipeline(this.dev, this.pipeline, null);
		vkDestroyPipelineLayout(this.dev, this.pipeLayout, null);
		vkDestroyDescriptorPool(this.dev, this.dsPool, null);
		vkDestroyDescriptorSetLayout(this.dev, this.dsLayout, null);
		this.out.free();
	}
}
