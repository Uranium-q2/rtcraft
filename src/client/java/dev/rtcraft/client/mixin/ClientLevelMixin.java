package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.WorldAccel;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Block changes on the client mark the affected RT sections for a rebuild. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
	@Inject(method = "sendBlockUpdated", at = @At("HEAD"))
	private void rtcraft$onBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
		WorldAccel w = RtContext.world();
		if (w != null && oldState != newState) w.onBlockChanged(pos);
	}
}
