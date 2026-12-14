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
		} catch (Throwable t) {
			RTCraftClient.LOG.error("Ray tracing self-test crashed, RT disabled", t);
			available = false;
		}
	}

	public static boolean isAvailable() {
		return available;
	}

	public static VulkanDevice device() {
		return device;
	}

	private RtContext() {}
}
