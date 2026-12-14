package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtShadows;
import dev.rtcraft.client.rt.RtUpscale;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Runs the RT shadow pass right after the level frame graph (sky, terrain, entities, translucents) has executed. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
	@Shadow @Final private GameRenderer gameRenderer;
	@Shadow @Final private LevelRenderState levelRenderState;

	@Inject(
		method = "render",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute", shift = At.Shift.AFTER))
	private void rtcraft$afterLevel(CallbackInfo ci) {
		RtUpscale.captureCamera(this.levelRenderState.cameraRenderState);
		RtShadows shadows = RtContext.shadows();
		if (shadows == null) return;
		try {
			shadows.render(this.gameRenderer.mainRenderTarget(), this.levelRenderState.cameraRenderState, this.levelRenderState.skyRenderState);
		} catch (Throwable t) {
			RtContext.fail("shadow pass", t);
		}
	}

	/** Our sky draws its own soft clouds: skip vanilla's blocky ones while it is active. */
	@Inject(method = "shouldRenderClouds", at = @At("HEAD"), cancellable = true)
	private void rtcraft$noVanillaClouds(CallbackInfoReturnable<Boolean> cir) {
		RtShadows shadows = RtContext.shadows();
		if (shadows != null && shadows.drawsOwnSky(this.levelRenderState.skyRenderState)) cir.setReturnValue(false);
	}
}
