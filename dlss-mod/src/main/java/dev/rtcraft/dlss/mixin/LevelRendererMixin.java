package dev.rtcraft.dlss.mixin;

import dev.rtcraft.dlss.Upscaler;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Remembers this frame's camera (rotation and position) for the motion vectors. */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
	@Shadow @Final private LevelRenderState levelRenderState;

	@Inject(method = "render", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute", shift = At.Shift.AFTER))
	private void rtcraftDlss$afterLevel(CallbackInfo ci) {
		Upscaler.captureCamera(this.levelRenderState.cameraRenderState);
	}
}
