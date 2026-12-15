package dev.rtcraft.client.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtcraft.client.RTCraftClient;
import dev.rtcraft.client.rt.Dlss;
import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtFeatureSets;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceMixin {
	@Inject(method = "<init>", at = @At("TAIL"))
	private void rtcraft$onDeviceCreated(
		VulkanInstance instance,
		VulkanPhysicalDevice physicalDevice,
		FeatureSet enabledFeatureSet,
		VkDevice vkDevice,
		long vma,
		CheckpointExtension checkpointExtension,
		CallbackInfo ci
	) {
		boolean enabled = enabledFeatureSet.contains(RtFeatureSets.RAY_QUERY_FEATURESET);
		RtContext.onDeviceCreated((VulkanDevice) (Object) this, physicalDevice.deviceName(), enabled);
		FeatureSet dlss = RtFeatureSets.dlssFeatureSet();
		if (dlss != null && enabledFeatureSet.contains(dlss)) {
			RtContext.initDlss(vkDevice);
		} else if (dlss != null) {
			RTCraftClient.LOG.info("RTCraft DLSS: device lacks the NGX extensions, DLSS unavailable");
		}
	}

	/** NGX holds Vulkan objects of its own: shut it down while the device is still alive. */
	@Inject(method = "close", at = @At("HEAD"))
	private void rtcraft$beforeClose(CallbackInfo ci) {
		if (!Dlss.ready()) return;
		org.lwjgl.vulkan.VK10.vkDeviceWaitIdle(((VulkanDevice) (Object) this).vkDevice());
		Dlss.shutdown();
	}
}
