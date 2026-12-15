package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.RtShadows;
import net.minecraft.client.renderer.SubmitNodeCollection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The round blob under mobs makes way for their ray traced shadow. */
@Mixin(SubmitNodeCollection.class)
abstract class SubmitNodeCollectionMixin {
	@Inject(method = "submitShadow", at = @At("HEAD"), cancellable = true)
	private void rtcraft$noBlob(CallbackInfo ci) {
		RtShadows shadows = RtContext.shadows();
		if (shadows != null && shadows.tracesEntities()) ci.cancel();
	}
}
