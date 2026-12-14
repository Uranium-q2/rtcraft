package dev.rtcraft.client.rt;

import static dev.rtcraft.client.rt.VkMem.check;
import static org.lwjgl.util.vma.Vma.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.vkGetBufferDeviceAddress;

import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.util.vma.VmaVulkanFunctions;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;

/**
 * RTCraft's own VMA allocator (with buffer device address enabled), so thousands of small
 * per-section buffers do not hit the driver's allocation-count limit.
 */
public final class GpuAlloc implements AutoCloseable {
	public enum Kind { DEVICE, UPLOAD, READBACK }

	public final class Buf {
		public final long buffer;
		public final long allocation;
		public final long size;
		public final long address;
		public final long mapped;

		Buf(long buffer, long allocation, long size, long address, long mapped) {
			this.buffer = buffer;
			this.allocation = allocation;
			this.size = size;
			this.address = address;
			this.mapped = mapped;
		}

		public void flush() {
			vmaFlushAllocation(GpuAlloc.this.allocator, this.allocation, 0L, VK_WHOLE_SIZE);
		}

		public void invalidate() {
			vmaInvalidateAllocation(GpuAlloc.this.allocator, this.allocation, 0L, VK_WHOLE_SIZE);
		}

		public void free() {
			vmaDestroyBuffer(GpuAlloc.this.allocator, this.buffer, this.allocation);
			GpuAlloc.this.liveBytes -= this.size;
		}
	}

	private final VkDevice device;
	private final long allocator;
	private long liveBytes;

	public GpuAlloc(VkDevice device) {
		this.device = device;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VmaVulkanFunctions functions = VmaVulkanFunctions.calloc(stack).set(device.getPhysicalDevice().getInstance(), device);
			VmaAllocatorCreateInfo ci = VmaAllocatorCreateInfo.calloc(stack)
				.flags(VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT)
				.physicalDevice(device.getPhysicalDevice())
				.device(device)
				.instance(device.getPhysicalDevice().getInstance())
				.pVulkanFunctions(functions)
				.vulkanApiVersion(VK12.VK_API_VERSION_1_2);
			PointerBuffer pb = stack.mallocPointer(1);
			check(vmaCreateAllocator(ci, pb), "vmaCreateAllocator");
			this.allocator = pb.get(0);
		}
	}

	public Buf create(long size, int usage, Kind kind, long minAlignment) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(size)
				.usage(usage | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT)
				.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo aci = VmaAllocationCreateInfo.calloc(stack);
			switch (kind) {
				case DEVICE -> aci.usage(VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
				case UPLOAD -> aci.usage(VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
					.flags(VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT);
				case READBACK -> aci.usage(VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
					.flags(VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT | VMA_ALLOCATION_CREATE_MAPPED_BIT);
			}
			LongBuffer pBuffer = stack.mallocLong(1);
			PointerBuffer pAlloc = stack.mallocPointer(1);
			VmaAllocationInfo info = VmaAllocationInfo.calloc(stack);
			// minAlignment is honoured by callers via slack + manual align-up (Mojang's VMA build lacks vmaCreateBufferWithAlignment)
			check(vmaCreateBuffer(this.allocator, bci, aci, pBuffer, pAlloc, info), "vmaCreateBuffer");
			long buffer = pBuffer.get(0);
			long address = vkGetBufferDeviceAddress(this.device, VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer));
			this.liveBytes += size;
			return new Buf(buffer, pAlloc.get(0), size, address, info.pMappedData());
		}
	}

	/** A 2D device-local image with one view. */
	public final class Img {
		public final long image, allocation, view;
		public final int width, height, format;

		Img(long image, long allocation, long view, int width, int height, int format) {
			this.image = image;
			this.allocation = allocation;
			this.view = view;
			this.width = width;
			this.height = height;
			this.format = format;
		}

		public void free() {
			vkDestroyImageView(GpuAlloc.this.device, this.view, null);
			vmaDestroyImage(GpuAlloc.this.allocator, this.image, this.allocation);
			GpuAlloc.this.liveBytes -= (long) this.width * this.height * 4;
		}
	}

	public Img createImage(int width, int height, int format, int usage) {
		return createImage(width, height, 0, format, usage);
	}

	/** layers > 0: a 2D array image (and array view) with that many layers; 0: a plain 2D image. */
	public Img createImage(int width, int height, int layers, int format, int usage) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			org.lwjgl.vulkan.VkImageCreateInfo ici = org.lwjgl.vulkan.VkImageCreateInfo.calloc(stack).sType$Default()
				.imageType(VK_IMAGE_TYPE_2D)
				.format(format)
				.mipLevels(1)
				.arrayLayers(Math.max(layers, 1))
				.samples(VK_SAMPLE_COUNT_1_BIT)
				.tiling(VK_IMAGE_TILING_OPTIMAL)
				.usage(usage)
				.sharingMode(VK_SHARING_MODE_EXCLUSIVE)
				.initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
			ici.extent().set(width, height, 1);
			VmaAllocationCreateInfo aci = VmaAllocationCreateInfo.calloc(stack).usage(VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
			LongBuffer pImage = stack.mallocLong(1);
			PointerBuffer pAlloc = stack.mallocPointer(1);
			check(vmaCreateImage(this.allocator, ici, aci, pImage, pAlloc, null), "vmaCreateImage");
			org.lwjgl.vulkan.VkImageViewCreateInfo vci = org.lwjgl.vulkan.VkImageViewCreateInfo.calloc(stack).sType$Default()
				.image(pImage.get(0))
				.viewType(layers > 0 ? VK_IMAGE_VIEW_TYPE_2D_ARRAY : VK_IMAGE_VIEW_TYPE_2D)
				.format(format);
			vci.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(Math.max(layers, 1));
			LongBuffer pView = stack.mallocLong(1);
			check(vkCreateImageView(this.device, vci, null, pView), "vkCreateImageView");
			this.liveBytes += (long) width * height * 4; // (statistics only)
			return new Img(pImage.get(0), pAlloc.get(0), pView.get(0), width, height, format);
		}
	}

	public long liveBytes() {
		return this.liveBytes;
	}

	@Override
	public void close() {
		vmaDestroyAllocator(this.allocator);
	}
}
