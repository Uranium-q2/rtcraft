package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtConfig;
import dev.rtcraft.client.rt.RtContext;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.WaterFluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla's tiny dark "underwater" specks are normally hidden a few blocks away by the thick water fog. With RT water
 * that fog is pushed far away, so they would be visible all through the water as a mess of dots: skip them then.
 */
@Mixin(WaterFluid.class)
abstract class WaterFluidMixin {
	@Redirect(method = "animateTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/Level;addParticle(Lnet/minecraft/core/particles/ParticleOptions;DDDDDD)V"))
	private void rtcraft$skipSpecks(Level level, ParticleOptions particle, double x, double y, double z, double dx, double dy, double dz) {
		if (RtContext.shadows() != null && RtConfig.drawing() && RtConfig.water()) return;
		level.addParticle(particle, x, y, z, dx, dy, dz);
	}
}
