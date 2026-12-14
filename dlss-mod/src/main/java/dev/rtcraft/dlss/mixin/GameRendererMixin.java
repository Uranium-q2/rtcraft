package dev.rtcraft.dlss.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.rtcraft.dlss.DlssClient;
import dev.rtcraft.dlss.Upscaler;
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
 * While DLSS runs, the level is drawn with a jittered projection into a smaller target that stands in for the main
 * target; afterwards DLSS rebuilds the full-size image into the real main target and the GUI is drawn on top.
 */
@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	@Shadow @Final @Mutable private RenderTarget mainRenderTarget;
	@Shadow @Final private List<PostChain> appliedPostEffects;
	@Unique private RenderTarget rtcraftDlss$full;
	@Unique private boolean rtcraftDlss$warned;

	@ModifyArg(
		method = "renderLevel",
		at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
			ordinal = 0))
	private Matrix4f rtcraftDlss$jitter(Matrix4f projection) {
		return Upscaler.jitterProjection(projection);
	}

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"))
	private void rtcraftDlss$begin(CallbackInfo ci) {
		this.rtcraftDlss$full = null;
		RenderTarget full = this.mainRenderTarget;
		// post effects (spectating a mob) need the level and the 3D HUD at the same size: render natively then
		if (!this.appliedPostEffects.isEmpty() || !Upscaler.beginFrame(full.width, full.height)) {
			Upscaler.beginFrame(0, 0);
			Upscaler up = Upscaler.get();
			if (up != null) up.dropHistory();
			return;
		}
		Upscaler up = Upscaler.get();
		if (up == null) {
			Upscaler.beginFrame(0, 0);
			return;
		}
		this.mainRenderTarget = up.lowTarget(Upscaler.width(), Upscaler.height());
		this.rtcraftDlss$full = full;
	}

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V", shift = At.Shift.AFTER))
	private void rtcraftDlss$end(CallbackInfo ci) {
		RenderTarget full = this.rtcraftDlss$full;
		if (full == null) return;
		RenderTarget low = this.mainRenderTarget;
		this.mainRenderTarget = full;
		this.rtcraftDlss$full = null;
		try {
			Upscaler up = Upscaler.get();
			if (up != null) up.evaluate(low, full); // on failure DLSS turns itself off from the next frame on
		} catch (Throwable t) {
			if (!this.rtcraftDlss$warned) {
				this.rtcraftDlss$warned = true;
				DlssClient.LOG.error("DLSS failed", t);
			}
		}
	}
}
