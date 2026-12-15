package dev.rtcraft.dlss.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtcraft.dlss.Dlss;
import dev.rtcraft.dlss.DlssClient;
import dev.rtcraft.dlss.Upscaler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceMixin {
	@Inject(method = "<init>", at = @At("TAIL"))
	private void rtcraftDlss$onDeviceCreated(VulkanInstance instance, VulkanPhysicalDevice physicalDevice, FeatureSet enabledFeatureSet,
			VkDevice vk, long vma, CheckpointExtension checkpointExtension, CallbackInfo ci) {
		FeatureSet dlss = Dlss.featureSet();
		if (dlss == null) return;
		if (!enabledFeatureSet.contains(dlss)) {
			DlssClient.LOG.info("The GPU lacks the NGX device extensions, DLSS unavailable");
			return;
		}
		Upscaler.setDevice((VulkanDevice) (Object) this);
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long gipa = VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr");
			long gdpa = VK10.vkGetInstanceProcAddr(vk.getPhysicalDevice().getInstance(), stack.UTF8("vkGetDeviceProcAddr"));
			Dlss.init(vk.getPhysicalDevice().getInstance().address(), vk.getPhysicalDevice().address(), vk.address(), gipa, gdpa);
		} catch (Throwable t) {
			DlssClient.LOG.warn("DLSS init failed", t);
		}
	}

	/** NGX holds Vulkan objects of its own: release them while the device is still alive. */
	@Inject(method = "close", at = @At("HEAD"))
	private void rtcraftDlss$beforeClose(CallbackInfo ci) {
		if (!Dlss.ready()) return;
		VK10.vkDeviceWaitIdle(((VulkanDevice) (Object) this).vkDevice());
		Upscaler.shutdown();
		Dlss.shutdown();
	}
}
