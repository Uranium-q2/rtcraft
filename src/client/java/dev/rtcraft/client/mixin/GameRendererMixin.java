package dev.rtcraft.client.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.rtcraft.client.RTCraftClient;
import dev.rtcraft.client.rt.RtConfig;
import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtShadows;
import dev.rtcraft.client.rt.RtUpscale;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures the exact level projection (including view bobbing and nausea skew) for depth reconstruction, and
 * implements the render scale: while the level is drawn, the main target is swapped for a smaller one, which is
 * scaled up into the real main target afterwards (the GUI is then drawn at full resolution).
 */
@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	@Shadow @Final @Mutable private RenderTarget mainRenderTarget;
	@Shadow @Final private List<PostChain> appliedPostEffects;
	@Unique private RenderTarget rtcraft$full;
	@Unique private boolean rtcraft$warned;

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

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"))
	private void rtcraft$beginScaledLevel(CallbackInfo ci) {
		this.rtcraft$full = null;
		int percent = RtConfig.renderScale();
		// post effects (spectating a mob) need the level and the 3D HUD at the same size: render natively then
		if (percent >= 100 || !this.appliedPostEffects.isEmpty()) return;
		RtUpscale up = RtUpscale.get();
		if (up == null) return;
		RenderTarget full = this.mainRenderTarget;
		this.mainRenderTarget = up.lowTarget(full.width, full.height, percent / 100f);
		this.rtcraft$full = full;
	}

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V", shift = At.Shift.AFTER))
	private void rtcraft$endScaledLevel(CallbackInfo ci) {
		RenderTarget full = this.rtcraft$full;
		if (full == null) return;
		RenderTarget low = this.mainRenderTarget;
		this.mainRenderTarget = full;
		this.rtcraft$full = null;
		try {
			RtUpscale.get().upscale(low, full, RtConfig.sharpness());
		} catch (Throwable t) {
			if (!this.rtcraft$warned) {
				this.rtcraft$warned = true;
				RTCraftClient.LOG.error("RTCraft upscale failed, going back to 100% render scale", t);
			}
			RtConfig.setRenderScale(100);
		}
	}
}
