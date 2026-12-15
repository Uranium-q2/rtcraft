package dev.rtcraft.client.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtShadows;
import dev.rtcraft.client.rt.RtUpscale;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Runs the RT shadow pass right after the level frame graph (sky, terrain, entities, translucents) has executed. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
	@Shadow @Final private GameRenderer gameRenderer;
	@Shadow @Final private LevelRenderState levelRenderState;
	@Shadow @Final private LevelTargetBundle targets;
	@Shadow @Final private net.minecraft.client.renderer.entity.EntityRenderDispatcher entityRenderDispatcher;
	@Unique private RenderPass rtcraft$split;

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

	/**
	 * Keeps a copy of the level from just before translucent blocks (glass, ice, water) are drawn, so the RT pass can
	 * light what is behind them. The game draws both in one render pass, which has to be split for the copy. Not
	 * required: with a renderer mod that replaces this code the RT pass goes without the copy.
	 */
	@Inject(method = "executeClassicTransparency", require = 0, at = @At(value = "INVOKE_STRING", // before the pass is read for the call
		target = "Lnet/minecraft/util/profiling/ProfilerFiller;push(Ljava/lang/String;)V", args = "ldc=translucentTerrain"))
	private void rtcraft$splitPass(CallbackInfo ci, @Local(argsOnly = true) LocalRef<RenderPass> pass) {
		this.rtcraft$split = null;
		RtShadows shadows = RtContext.shadows();
		if (shadows == null || !shadows.wantsOpaque(this.levelRenderState.skyRenderState)) return;
		RenderTarget main = this.gameRenderer.mainRenderTarget();
		pass.get().close(); // closing it again later does nothing
		shadows.captureOpaque(main);
		RenderPass next = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Main (translucent)",
			RenderPassLayouts.COLOR_DEPTH, main.getColorTextureView(), Optional.empty(), main.getDepthTextureView(), OptionalDouble.empty());
		RenderSystem.bindDefaultUniforms(next);
		next.setUniform("WaterMaskSampler", this.targets.waterMask.get().getColorTextureView(),
			RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
		pass.set(next);
		this.rtcraft$split = next;
	}

	@Inject(method = "executeClassicTransparency", require = 0, at = @At("RETURN"))
	private void rtcraft$endSplitPass(CallbackInfo ci) {
		if (this.rtcraft$split != null) this.rtcraft$split.close();
		this.rtcraft$split = null;
	}

	/** The same copy with "improved transparency", which has a render pass of its own. */
	@Inject(method = "executeOit", require = 0, at = @At("HEAD"))
	private void rtcraft$beforeOit(CallbackInfo ci) {
		RtShadows shadows = RtContext.shadows();
		if (shadows != null && shadows.wantsOpaque(this.levelRenderState.skyRenderState)) shadows.captureOpaque(this.gameRenderer.mainRenderTarget());
	}

	/** Records mobs and players for the rays, also the ones outside of the view. */
	@Inject(method = "submitFeatures", at = @At("HEAD"))
	private void rtcraft$captureEntities(CallbackInfo ci) {
		RtShadows shadows = RtContext.shadows();
		if (shadows == null) return;
		try {
			shadows.captureEntities(this.entityRenderDispatcher, this.levelRenderState.cameraRenderState, this.levelRenderState.skyRenderState);
		} catch (Throwable t) {
			RtContext.fail("entity capture", t);
		}
	}

	/** Our sky draws its own soft clouds: skip vanilla's blocky ones while it is active. */
	@Inject(method = "shouldRenderClouds", at = @At("HEAD"), cancellable = true)
	private void rtcraft$noVanillaClouds(CallbackInfoReturnable<Boolean> cir) {
		RtShadows shadows = RtContext.shadows();
		if (shadows != null && shadows.drawsOwnSky(this.levelRenderState.skyRenderState)) cir.setReturnValue(false);
	}
}
