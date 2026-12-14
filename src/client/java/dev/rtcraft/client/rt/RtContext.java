package dev.rtcraft.client.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.rtcraft.client.RTCraftClient;
import org.lwjgl.vulkan.VkDevice;

/** Global RT state. Set once when the game creates its Vulkan device. */
public final class RtContext {
	private static volatile boolean available;
	private static VulkanDevice device;

	public static void onDeviceCreated(VulkanDevice vulkanDevice, String deviceName, boolean featureSetEnabled) {
		device = vulkanDevice;
		if (!featureSetEnabled) {
			RTCraftClient.LOG.warn("Ray tracing NOT available on [{}]: GPU or driver lacks ray query support", deviceName);
			available = false;
			return;
		}

		VkDevice vk = vulkanDevice.vkDevice();
		boolean caps = vk.getCapabilities().VK_KHR_acceleration_structure && vk.getCapabilities().VK_KHR_ray_query;
		if (!caps) {
			RTCraftClient.LOG.warn("Ray query FeatureSet enabled but LWJGL capabilities missing on [{}]", deviceName);
			available = false;
			return;
		}

		RTCraftClient.LOG.info("Hardware ray tracing extensions ENABLED on [{}]", deviceName);
		try {
			available = RtSelfTest.run(vulkanDevice);
			if (available) {
				world = new WorldAccel(vulkanDevice);
				shadows = new RtShadows(vulkanDevice);
			}
		} catch (Throwable t) {
			RTCraftClient.LOG.error("Ray tracing init crashed, RT disabled", t);
			available = false;
			world = null;
			shadows = null;
		}
	}

	/** Starts NGX (DLSS) on the game's device. */
	public static void initDlss(VkDevice vk) {
		try {
			long gipa = org.lwjgl.vulkan.VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
			long instance = vk.getPhysicalDevice().getInstance().address();
			long gdpa;
			try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
				gdpa = org.lwjgl.vulkan.VK10.vkGetInstanceProcAddr(vk.getPhysicalDevice().getInstance(), stack.UTF8("vkGetDeviceProcAddr"));
			}
			Dlss.init(instance, vk.getPhysicalDevice().address(), vk.address(), gipa, gdpa);
		} catch (Throwable t) {
			RTCraftClient.LOG.warn("RTCraft DLSS init failed", t);
		}
	}

	public static boolean isAvailable() {
		return available;
	}

	/** World acceleration structure, or null when RT is unavailable. */
	public static WorldAccel world() {
		return world;
	}

	/** Called on any RT failure at runtime: keep the game running, just turn RT off. */
	public static void fail(String where, Throwable t) {
		RTCraftClient.LOG.error("Ray tracing failed in {}, disabling RT for this session", where, t);
		available = false;
		world = null;
		shadows = null;
	}

	private static WorldAccel world;

	public static VulkanDevice device() {
		return device;
	}

	/**
	 * Destroys GPU objects only after every game frame submitted so far has finished on the GPU
	 * (the game's frames may still be tracing against them).
	 */
	public static void defer(Runnable destroy) {
		VulkanDevice d = device;
		if (d == null) {
			destroy.run();
			return;
		}
		d.createCommandEncoder().queueForDestroy(destroy::run);
	}

	private static RtShadows shadows;

	/** Ray traced sun shadows pass, or null when RT is unavailable. */
	public static RtShadows shadows() {
		return available ? shadows : null;
	}

	private RtContext() {}
}
