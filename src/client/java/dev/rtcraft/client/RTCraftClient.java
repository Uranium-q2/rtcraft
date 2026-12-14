package dev.rtcraft.client;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RTCraftClient implements ClientModInitializer {
	public static final String MOD_ID = "rtcraft";
	public static final Logger LOG = LoggerFactory.getLogger("RTCraft");

	@Override
	public void onInitializeClient() {
		LOG.info("RTCraft loaded: hardware ray tracing support is experimental");
	}
}
