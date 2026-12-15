package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtConfig;
import dev.rtcraft.client.rt.RtContext;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.environment.WaterFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * With RT water on, the RT pass draws the under-water look itself (depth darkening, green-teal haze, light shafts),
 * so vanilla's thick blue water fog is pushed far away instead of covering it.
 */
@Mixin(WaterFogEnvironment.class)
abstract class WaterFogEnvironmentMixin {
	@Inject(method = "setupFog", at = @At("TAIL"))
	private void rtcraft$clearWaterFog(FogData fog, Camera camera, ClientLevel level, float renderDistance, DeltaTracker deltaTracker,
			CallbackInfo ci) {
		if (RtContext.shadows() == null || !RtConfig.drawing() || !RtConfig.water()) return;
		fog.environmentalStart = Math.max(fog.environmentalStart, 48f);
		fog.environmentalEnd = Math.max(fog.environmentalEnd, 192f);
		fog.skyEnd = fog.environmentalEnd;
		fog.cloudEnd = fog.environmentalEnd;
	}
}
