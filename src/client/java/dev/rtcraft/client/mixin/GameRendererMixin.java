package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtShadows;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Captures the exact level projection (including view bobbing and nausea skew) for depth reconstruction. */
@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	@ModifyArg(
		method = "renderLevel",
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
			ordinal = 0))
	private Matrix4f rtcraft$captureProjection(Matrix4f projection) {
		RtShadows shadows = RtContext.shadows();
		if (shadows != null) shadows.setProjection(projection);
		return projection;
	}
}
