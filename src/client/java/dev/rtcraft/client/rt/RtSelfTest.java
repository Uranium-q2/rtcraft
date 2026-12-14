package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.rtcraft.client.RTCraftClient;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * End-to-end proof that the RT cores work inside Minecraft's own VkDevice:
 * one triangle -> BLAS -> TLAS -> compute shader with rayQueryEXT -> read back hit distances.
 */
final class RtSelfTest {
	private static final String SHADER = """
		#version 460
		#extension GL_EXT_ray_query : require
		layout(local_size_x = 1) in;
		layout(binding = 0) uniform accelerationStructureEXT tlas;
		layout(binding = 1, std430) buffer Result { float t[2]; } result;

		float trace(vec3 origin, vec3 dir) {
			rayQueryEXT q;
			rayQueryInitializeEXT(q, tlas, gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, 0xFF, origin, 0.001, dir, 100.0);
			while (rayQueryProceedEXT(q)) {}
			if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {
				return rayQueryGetIntersectionTEXT(q, true);
			}
			return -1.0;
		}

		void main() {
			result.t[0] = trace(vec3(0.25, 0.25, -1.0), vec3(0.0, 0.0, 1.0)); // should hit at t = 1
			result.t[1] = trace(vec3(5.0, 5.0, -1.0), vec3(0.0, 0.0, 1.0));   // should miss
		}
		""";

	static boolean run(VulkanDevice vulkanDevice) {
		VkDevice dev = vulkanDevice.vkDevice();
		VulkanQueue queue = vulkanDevice.graphicsQueue();
		VkMem mem = new VkMem(dev);
		long t0 = System.nanoTime();

		VkMem.Buffer vertices = null, blasBuf = null, tlasBuf = null, scratch = null, instances = null, out = null;
		long blas = 0, tlas = 0, cmdPool = 0, dsLayout = 0, dsPool = 0, pipeLayout = 0, pipeline = 0, shaderModule = 0;
		ByteBuffer spirv = null;

		try (MemoryStack stack = MemoryStack.stackPush()) {
			LongBuffer lb = stack.mallocLong(1);

			// --- device limits
			VkPhysicalDeviceAccelerationStructurePropertiesKHR asProps =
				VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
			VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(asProps.address());
			vkGetPhysicalDeviceProperties2(dev.getPhysicalDevice(), props2);
			long scratchAlign = Math.max(1, asProps.minAccelerationStructureScratchOffsetAlignment());

			// --- geometry: one triangle in the z = 0 plane
			vertices = mem.create(9 * 4, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
			FloatBuffer vf = vertices.map().asFloatBuffer();
			vf.put(new float[] {0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f});

			// --- BLAS
			VkAccelerationStructureGeometryKHR.Buffer blasGeom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
			blasGeom.sType$Default()
				.geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
				.flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
			VkAccelerationStructureGeometryTrianglesDataKHR tri = blasGeom.geometry().triangles();
			tri.sType$Default()
				.vertexFormat(VK_FORMAT_R32G32B32_SFLOAT)
				.vertexStride(12)
				.maxVertex(2)
				.indexType(VK_INDEX_TYPE_NONE_KHR);
			tri.vertexData().deviceAddress(vertices.address);

			VkAccelerationStructureBuildGeometryInfoKHR.Buffer blasInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
			blasInfo.sType$Default()
				.type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR)
				.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
				.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
				.geometryCount(1)
				.pGeometries(blasGeom);

			VkAccelerationStructureBuildSizesInfoKHR blasSizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
			vkGetAccelerationStructureBuildSizesKHR(dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, blasInfo.get(0), stack.ints(1), blasSizes);

			blasBuf = mem.create(blasSizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
			blas = createAs(dev, stack, blasBuf, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR);

			// --- TLAS (one instance, identity transform)
			instances = mem.create(VkAccelerationStructureInstanceKHR.SIZEOF, VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR, true);
			VkAccelerationStructureDeviceAddressInfoKHR blasAddrInfo =
				VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(blas);
			long blasAddress = vkGetAccelerationStructureDeviceAddressKHR(dev, blasAddrInfo);
			VkAccelerationStructureInstanceKHR inst = VkAccelerationStructureInstanceKHR.create(instances.mappedAddress());
			inst.transform().matrix(stack.floats(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f));
			inst.instanceCustomIndex(0)
				.mask(0xFF)
				.instanceShaderBindingTableRecordOffset(0)
				.flags(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR)
				.accelerationStructureReference(blasAddress);

			VkAccelerationStructureGeometryKHR.Buffer tlasGeom = VkAccelerationStructureGeometryKHR.calloc(1, stack);
			tlasGeom.sType$Default()
				.geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR)
				.flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
			VkAccelerationStructureGeometryInstancesDataKHR instData = tlasGeom.geometry().instances();
			instData.sType$Default().arrayOfPointers(false);
			instData.data().deviceAddress(instances.address);

			VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
			tlasInfo.sType$Default()
				.type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR)
				.flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
				.mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR)
				.geometryCount(1)
				.pGeometries(tlasGeom);

			VkAccelerationStructureBuildSizesInfoKHR tlasSizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
			vkGetAccelerationStructureBuildSizesKHR(dev, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, tlasInfo.get(0), stack.ints(1), tlasSizes);

			tlasBuf = mem.create(tlasSizes.accelerationStructureSize(), VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR, false);
			tlas = createAs(dev, stack, tlasBuf, VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR);

			// one scratch buffer, reused for both builds (barrier in between)
			long scratchSize = Math.max(blasSizes.buildScratchSize(), tlasSizes.buildScratchSize()) + scratchAlign;
			scratch = mem.create(scratchSize, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false);
			long scratchAddr = alignUp(scratch.address, scratchAlign);

			blasInfo.dstAccelerationStructure(blas);
			blasInfo.scratchData().deviceAddress(scratchAddr);
			tlasInfo.dstAccelerationStructure(tlas);
			tlasInfo.scratchData().deviceAddress(scratchAddr);

			// --- output buffer
			out = mem.create(8, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
			out.map().putFloat(0, -2f).putFloat(4, -2f);

			// --- compute pipeline
			spirv = ShaderCompiler.compileCompute("rtcraft_selftest.comp", SHADER);
			VkShaderModuleCreateInfo smci = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spirv);
			check(vkCreateShaderModule(dev, smci, null, lb), "vkCreateShaderModule");
			shaderModule = lb.get(0);

			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
			bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
			VkDescriptorSetLayoutCreateInfo dslci = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
			check(vkCreateDescriptorSetLayout(dev, dslci, null, lb), "vkCreateDescriptorSetLayout");
			dsLayout = lb.get(0);

			VkDescriptorPoolSize.Buffer poolSizes = VkDescriptorPoolSize.calloc(2, stack);
			poolSizes.get(0).type(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			poolSizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
			VkDescriptorPoolCreateInfo dpci = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1).pPoolSizes(poolSizes);
			check(vkCreateDescriptorPool(dev, dpci, null, lb), "vkCreateDescriptorPool");
			dsPool = lb.get(0);

			VkDescriptorSetAllocateInfo dsai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(dsPool)
				.pSetLayouts(stack.longs(dsLayout));
			check(vkAllocateDescriptorSets(dev, dsai, lb), "vkAllocateDescriptorSets");
			long descriptorSet = lb.get(0);

			VkWriteDescriptorSetAccelerationStructureKHR asWrite = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack)
				.sType$Default()
				.pAccelerationStructures(stack.longs(tlas));
			VkDescriptorBufferInfo.Buffer outInfo = VkDescriptorBufferInfo.calloc(1, stack).buffer(out.handle).offset(0).range(VK_WHOLE_SIZE);
			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(2, stack);
			writes.get(0).sType$Default().pNext(asWrite.address()).dstSet(descriptorSet).dstBinding(0)
				.descriptorType(VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
			writes.get(1).sType$Default().dstSet(descriptorSet).dstBinding(1)
				.descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(outInfo);
			vkUpdateDescriptorSets(dev, writes, null);

			VkPipelineLayoutCreateInfo plci = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(dsLayout));
			check(vkCreatePipelineLayout(dev, plci, null, lb), "vkCreatePipelineLayout");
			pipeLayout = lb.get(0);

			VkComputePipelineCreateInfo.Buffer cpci = VkComputePipelineCreateInfo.calloc(1, stack);
			cpci.get(0).sType$Default().layout(pipeLayout);
			cpci.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(shaderModule).pName(stack.UTF8("main"));
			check(vkCreateComputePipelines(dev, VK_NULL_HANDLE, cpci, null, lb), "vkCreateComputePipelines");
			pipeline = lb.get(0);

			// --- record
			VkCommandPoolCreateInfo cpi = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
				.queueFamilyIndex(queue.queueFamilyIndex());
			check(vkCreateCommandPool(dev, cpi, null, lb), "vkCreateCommandPool");
			cmdPool = lb.get(0);
			VkCommandBufferAllocateInfo cbai = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
				.commandPool(cmdPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
			PointerBuffer pcb = stack.mallocPointer(1);
			check(vkAllocateCommandBuffers(dev, cbai, pcb), "vkAllocateCommandBuffers");
			VkCommandBuffer cmd = new VkCommandBuffer(pcb.get(0), dev);

			check(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");

			VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack).primitiveCount(1);
			vkCmdBuildAccelerationStructuresKHR(cmd, blasInfo, stack.pointers(range.address()));
			asBarrier(cmd, stack, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR,
				VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR,
				VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR | VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR);
			vkCmdBuildAccelerationStructuresKHR(cmd, tlasInfo, stack.pointers(range.address()));

			VkMemoryBarrier.Buffer toCompute = VkMemoryBarrier.calloc(1, stack).sType$Default()
				.srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR)
				.dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
			vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, toCompute, null, null);

			vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
			vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, stack.longs(descriptorSet), null);
			vkCmdDispatch(cmd, 1, 1, 1);

			VkMemoryBarrier.Buffer toHost = VkMemoryBarrier.calloc(1, stack).sType$Default()
				.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
				.dstAccessMask(VK_ACCESS_HOST_READ_BIT);
			vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, toHost, null, null);
			check(vkEndCommandBuffer(cmd), "vkEndCommandBuffer");

			// --- submit and wait (render thread, before the game renders anything)
			VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(cmd));
			check(vkQueueSubmit(queue.vkQueue(), submit, VK_NULL_HANDLE), "vkQueueSubmit");
			check(vkQueueWaitIdle(queue.vkQueue()), "vkQueueWaitIdle");

			float hit = out.map().getFloat(0);
			float miss = out.map().getFloat(4);
			double ms = (System.nanoTime() - t0) / 1e6;
			boolean ok = Math.abs(hit - 1f) < 1e-3f && miss < 0f;
			if (ok) {
				RTCraftClient.LOG.info("RT self-test PASSED in {} ms: ray hit at t={} (expected 1.0), second ray missed as expected", String.format("%.1f", ms), hit);
			} else {
				RTCraftClient.LOG.error("RT self-test FAILED: hit t={} (expected 1.0), miss t={} (expected -1)", hit, miss);
			}
			return ok;
		} finally {
			if (spirv != null) MemoryUtil.memFree(spirv);
			if (pipeline != 0) vkDestroyPipeline(dev, pipeline, null);
			if (pipeLayout != 0) vkDestroyPipelineLayout(dev, pipeLayout, null);
			if (dsPool != 0) vkDestroyDescriptorPool(dev, dsPool, null);
			if (dsLayout != 0) vkDestroyDescriptorSetLayout(dev, dsLayout, null);
			if (shaderModule != 0) vkDestroyShaderModule(dev, shaderModule, null);
			if (cmdPool != 0) vkDestroyCommandPool(dev, cmdPool, null);
			if (tlas != 0) vkDestroyAccelerationStructureKHR(dev, tlas, null);
			if (blas != 0) vkDestroyAccelerationStructureKHR(dev, blas, null);
			for (VkMem.Buffer b : new VkMem.Buffer[] {out, scratch, instances, tlasBuf, blasBuf, vertices}) {
				if (b != null) b.close();
			}
			mem.free();
		}
	}

	private static long createAs(VkDevice dev, MemoryStack stack, VkMem.Buffer storage, int type) {
		VkAccelerationStructureCreateInfoKHR ci = VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
			.buffer(storage.handle)
			.offset(0)
			.size(storage.size)
			.type(type);
		LongBuffer lb = stack.mallocLong(1);
		check(vkCreateAccelerationStructureKHR(dev, ci, null, lb), "vkCreateAccelerationStructureKHR");
		return lb.get(0);
	}

	private static void asBarrier(VkCommandBuffer cmd, MemoryStack stack, int stage, int src, int dst) {
		VkMemoryBarrier.Buffer b = VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(src).dstAccessMask(dst);
		vkCmdPipelineBarrier(cmd, stage, stage, 0, b, null, null);
	}

	private static long alignUp(long v, long a) {
		return (v + a - 1) / a * a;
	}

	private RtSelfTest() {}
}
