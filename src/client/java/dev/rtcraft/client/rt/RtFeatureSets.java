package dev.rtcraft.client.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import java.util.Set;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;

/** Device extensions + features needed for hardware ray queries. Registered as an optional FeatureSet. */
public final class RtFeatureSets {
	public static final VulkanPNextStruct ACCEL_STRUCT_FEATURES =
		new VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class);
	public static final VulkanPNextStruct RAY_QUERY_FEATURES =
		new VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR.class);

	public static final FeatureSet RAY_QUERY_FEATURESET = new FeatureSet(
		"RTCraft Ray Query",
		Set.of("VK_KHR_acceleration_structure", "VK_KHR_ray_query", "VK_KHR_deferred_host_operations"),
		Set.of(
			new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
			new VulkanFeature(ACCEL_STRUCT_FEATURES, "accelerationStructure"),
			new VulkanFeature(RAY_QUERY_FEATURES, "rayQuery")
		)
	);

	private static FeatureSet dlss;

	/** Device extensions NGX needs for DLSS, or null when the DLSS bridge is not available. */
	public static synchronized FeatureSet dlssFeatureSet() {
		if (dlss == null) {
			Set<String> ext = Dlss.requiredDeviceExtensions();
			if (ext.isEmpty()) return null;
			dlss = new FeatureSet("RTCraft DLSS", ext, Set.of());
		}
		return dlss;
	}

	public static boolean disabledByUser() {
		return Boolean.getBoolean("rtcraft.disable");
	}

	private RtFeatureSets() {}
}
