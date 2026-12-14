package dev.rtcraft.dlss.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtcraft.dlss.Dlss;
import dev.rtcraft.dlss.DlssClient;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Asks for the device extensions NVIDIA NGX needs, as an optional FeatureSet: GPUs without them just skip it. */
@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeatureSetsMixin {
	@Inject(method = "optionalFeatureSets", at = @At("RETURN"))
	private static void rtcraftDlss$add(CallbackInfoReturnable<Set<FeatureSet>> cir) {
		FeatureSet dlss = Dlss.featureSet();
		if (dlss == null) return;
		DlssClient.LOG.info("Requesting device extensions {}", dlss.extensions());
		cir.getReturnValue().add(dlss);
	}
}
