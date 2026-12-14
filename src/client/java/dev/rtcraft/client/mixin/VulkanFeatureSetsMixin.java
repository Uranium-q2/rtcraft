package dev.rtcraft.client.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.rtcraft.client.RTCraftClient;
import dev.rtcraft.client.rt.RtFeatureSets;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Adds the ray query and DLSS FeatureSets to the optional ones; the game enables each only if the GPU supports it. */
@Mixin(value = VulkanFeatureSets.class, remap = false)
public abstract class VulkanFeatureSetsMixin {
	@Inject(method = "optionalFeatureSets", at = @At("RETURN"))
	private static void rtcraft$addRayQuery(CallbackInfoReturnable<Set<FeatureSet>> cir) {
		if (RtFeatureSets.disabledByUser()) {
			RTCraftClient.LOG.info("Ray tracing disabled with -Drtcraft.disable=true");
			return;
		}
		cir.getReturnValue().add(RtFeatureSets.RAY_QUERY_FEATURESET);
		FeatureSet dlss = RtFeatureSets.dlssFeatureSet();
		if (dlss != null) {
			RTCraftClient.LOG.info("RTCraft DLSS: requesting device extensions {}", dlss.extensions());
			cir.getReturnValue().add(dlss);
		}
	}
}
