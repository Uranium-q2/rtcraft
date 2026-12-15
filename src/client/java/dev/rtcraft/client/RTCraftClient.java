package dev.rtcraft.client;

import dev.rtcraft.client.rt.RtContext;
import dev.rtcraft.client.rt.WorldAccel;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RTCraftClient implements ClientModInitializer {
	public static final String MOD_ID = "rtcraft";
	public static final Logger LOG = LoggerFactory.getLogger("RTCraft");

	@Override
	public void onInitializeClient() {
		LOG.info("RTCraft loaded: hardware ray tracing support is experimental");
		JitWorkaround.apply();
		dev.rtcraft.client.rt.RtPacks.register();
		dev.rtcraft.client.rt.RtShaderPack.register();
		dev.rtcraft.client.rt.PbrMaterials.register();

		ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
			WorldAccel w = RtContext.world();
			if (w != null) w.onChunkLoad(level, chunk);
		});
		ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
			WorldAccel w = RtContext.world();
			if (w != null) w.onChunkUnload(level, chunk);
		});
		ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			if (DevCapture.ON) DevCapture.tick(mc);
			dev.rtcraft.client.rt.OtherShaders.tick(mc);
			WorldAccel w = RtContext.world();
			if (w == null) return;
			try {
				w.tick(mc);
			} catch (Throwable t) {
				RtContext.fail("world tick", t);
			}
		});
	}
}
