package dev.rtcraft.client.rt;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.vkGetBufferDeviceAddress;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

/** Small raw-Vulkan buffer helper. RTCraft owns its memory; it never touches the game's VMA allocator. */
public final class VkMem {
	public static void check(int result, String what) {
		if (result != VK_SUCCESS) {
			throw new IllegalStateException(what + " failed: VkResult " + result);
		}
	}

	public static final class Buffer implements AutoCloseable {
		private final VkDevice device;
		public final long handle;
		public final long memory;
		public final long size;
		public final long address;
		private long mapped;

		Buffer(VkDevice device, long handle, long memory, long size, long address) {
			this.device = device;
			this.handle = handle;
			this.memory = memory;
			this.size = size;
			this.address = address;
		}

		public ByteBuffer map() {
			if (this.mapped == 0L) {
				try (MemoryStack stack = MemoryStack.stackPush()) {
					PointerBuffer p = stack.mallocPointer(1);
					check(vkMapMemory(this.device, this.memory, 0L, this.size, 0, p), "vkMapMemory");
					this.mapped = p.get(0);
				}
			}
			return MemoryUtil.memByteBuffer(this.mapped, (int) this.size);
		}

		public long mappedAddress() {
			map();
			return this.mapped;
		}

		@Override
		public void close() {
			if (this.mapped != 0L) {
				vkUnmapMemory(this.device, this.memory);
				this.mapped = 0L;
			}
			vkDestroyBuffer(this.device, this.handle, null);
			vkFreeMemory(this.device, this.memory, null);
		}
	}

	private final VkDevice device;
	private final VkPhysicalDeviceMemoryProperties memoryProperties;

	public VkMem(VkDevice device) {
		this.device = device;
		this.memoryProperties = VkPhysicalDeviceMemoryProperties.calloc();
		vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(), this.memoryProperties);
	}

	public void free() {
		this.memoryProperties.free();
	}

	private int findMemoryType(int typeBits, int wanted) {
		for (int i = 0; i < this.memoryProperties.memoryTypeCount(); i++) {
			if ((typeBits & (1 << i)) != 0 && (this.memoryProperties.memoryTypes(i).propertyFlags() & wanted) == wanted) {
				return i;
			}
		}
		throw new IllegalStateException("No memory type for flags 0x" + Integer.toHexString(wanted));
	}

	/** Creates a buffer with SHADER_DEVICE_ADDRESS usage and device-address-capable memory. */
	public Buffer create(long size, int usage, boolean hostVisible) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			int fullUsage = usage | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
			VkBufferCreateInfo bci = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(size)
				.usage(fullUsage)
				.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
			LongBuffer lb = stack.mallocLong(1);
			check(vkCreateBuffer(this.device, bci, null, lb), "vkCreateBuffer");
			long buffer = lb.get(0);

			VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
			vkGetBufferMemoryRequirements(this.device, buffer, req);
			int props = hostVisible
				? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
				: VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;

			VkMemoryAllocateFlagsInfo flags = VkMemoryAllocateFlagsInfo.calloc(stack)
				.sType$Default()
				.flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
			VkMemoryAllocateInfo mai = VkMemoryAllocateInfo.calloc(stack)
				.sType$Default()
				.pNext(flags.address())
				.allocationSize(req.size())
				.memoryTypeIndex(findMemoryType(req.memoryTypeBits(), props));
			int r = vkAllocateMemory(this.device, mai, null, lb);
			if (r != VK_SUCCESS) {
				vkDestroyBuffer(this.device, buffer, null);
				check(r, "vkAllocateMemory");
			}
			long memory = lb.get(0);
			check(vkBindBufferMemory(this.device, buffer, memory, 0L), "vkBindBufferMemory");

			VkBufferDeviceAddressInfo addrInfo = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer);
			long address = vkGetBufferDeviceAddress(this.device, addrInfo);
			return new Buffer(this.device, buffer, memory, size, address);
		}
	}
}
