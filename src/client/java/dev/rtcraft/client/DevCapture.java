package dev.rtcraft.client;

import dev.rtcraft.client.rt.RtShadows;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.server.IntegratedServer;

/**
 * Development helper (-Drtcraft.devCapture=true): once in a world, sets a morning sun, waits for the RT
 * geometry to build, then saves before/after screenshots in four directions plus every debug view to
 * run/screenshots/rtcraft-*.png, and quits.
 */
final class DevCapture {
	static final boolean ON = Boolean.getBoolean("rtcraft.devCapture");

	private record Shot(String name, String command, boolean shadows, int debug) {}

	private static final List<Shot> SHOTS = new ArrayList<>();

	static {
		String[] dirs = {"a", "b", "c", "d"};
		for (int i = 0; i < dirs.length; i++) {
			String turn = "tp @p 11.5 93 -41.5 " + (i * 90) + " 35";
			SHOTS.add(new Shot("rtcraft-" + dirs[i] + "-rt", turn, true, 0));
			SHOTS.add(new Shot("rtcraft-" + dirs[i] + "-vanilla", null, false, 0));
		}
		SHOTS.add(new Shot("rtcraft-e-water-rt", "tp @p 11.5 78 -30.5 0 14", true, 0));
		SHOTS.add(new Shot("rtcraft-e-water-vanilla", null, false, 0));
		SHOTS.add(new Shot("rtcraft-e-water-mask", null, true, 4));
		SHOTS.add(new Shot("rtcraft-f-sunset-rt", "time set 12100", true, 0));
		SHOTS.add(new Shot("rtcraft-d-mask", null, true, 1));
		SHOTS.add(new Shot("rtcraft-d-normals", null, true, 2));
		SHOTS.add(new Shot("rtcraft-d-sky", null, true, 3));
		SHOTS.add(new Shot("rtcraft-d-ao", null, true, 5));
		SHOTS.add(new Shot("rtcraft-d-noon", "time set 6000", true, 0));
		SHOTS.add(new Shot("rtcraft-h-sky-noon", "tp @p 11.5 93 -41.5 90 -25", true, 0));
		SHOTS.add(new Shot("rtcraft-h-sky-sunset", "time set 12200", true, 0));
		SHOTS.add(new Shot("rtcraft-h-sky-night", "time set 18000", true, 0));
		// a closed stone room with a torch, a soul torch and a pillar between them and the camera
		SHOTS.add(new Shot("rtcraft-i-room-rt", "fill 0 120 -60 12 126 -48 stone hollow", true, 0));
		SHOTS.add(new Shot("rtcraft-i-room-rt", "setblock 3 121 -57 torch", true, 0));
		SHOTS.add(new Shot("rtcraft-i-room-rt", "setblock 9 121 -58 soul_torch", true, 0));
		SHOTS.add(new Shot("rtcraft-i-room-rt", "fill 6 121 -55 6 124 -55 stone", true, 0));
		SHOTS.add(new Shot("rtcraft-i-room-rt", "tp @p 10.5 122.2 -50.5 131 18", true, 0));
		SHOTS.add(new Shot("rtcraft-i-room-vanilla", null, false, 0));
		SHOTS.add(new Shot("rtcraft-l-underwater", "time set 5000", true, 0));
		SHOTS.add(new Shot("rtcraft-l-underwater", "tp @p 40.5 129 -66.5 45 -4", true, 0));
		SHOTS.add(new Shot("rtcraft-l-underwater-up", "tp @p 40.5 127 -66.5 45 -40", true, 0));
		SHOTS.add(new Shot("rtcraft-l-underwater-nv", "effect give @p night_vision 30 0 true", true, 0));
		SHOTS.add(new Shot("rtcraft-l-surface", "effect clear @p", true, 0));
		SHOTS.add(new Shot("rtcraft-l-surface", "tp @p 32.5 140 -76.5 0 30", true, 0));
		SHOTS.add(new Shot("rtcraft-j-scale100", "tp @p 11.5 78 -30.5 0 14", true, 0));
		SHOTS.add(new Shot("rtcraft-j-scale100", "time set 1800", true, 0));
		SHOTS.add(new Shot("rtcraft-j-scale67", "#scale:67", true, 0));
		SHOTS.add(new Shot("rtcraft-j-scale50", "#scale:50", true, 0));
		SHOTS.add(new Shot("rtcraft-j-scale50b", null, true, 0));
		SHOTS.add(new Shot("rtcraft-k-dlss-off", "#scale:100", true, 0));
		SHOTS.add(new Shot("rtcraft-k-dlss-quality", "#dlss:quality", true, 0));
		SHOTS.add(new Shot("rtcraft-k-dlss-performance", "#dlss:performance", true, 0));
		SHOTS.add(new Shot("rtcraft-k-dlss-ultra", "#dlss:ultraPerformance", true, 0));
		SHOTS.add(new Shot("rtcraft-g-settings", "#video", true, 0));
		SHOTS.add(new Shot("rtcraft-z-end", null, true, 0)); // lets the settings screenshot finish writing
	}

	private static final int WARMUP_TICKS = 300;
	private static final int SETTLE_TICKS = 40;

	private static int ticksInWorld;
	private static int shot = -1;
	private static int wait;

	static void tick(Minecraft mc) {
		if (mc.level == null || mc.player == null) return;
		ticksInWorld++;
		if (ticksInWorld == 5) {
			command(mc, "gamerule send_command_feedback false");
			command(mc, "gamerule sendCommandFeedback false");
			command(mc, "gamemode spectator @p");
			command(mc, "time set 1800");
			// a deep test pool (built now, so the RT world has rebuilt it before the shots)
			command(mc, "fill 19 111 -71 45 134 -45 glass hollow");
			command(mc, "fill 20 112 -70 44 112 -46 sand");
			command(mc, "fill 20 113 -70 44 134 -46 water");
			dev.rtcraft.client.rt.RtConfig.setDlssMode(dev.rtcraft.client.rt.Dlss.Mode.OFF);
			RTCraftClient.LOG.info("Dev capture: DLSS {}", dev.rtcraft.client.rt.Dlss.status());
		}
		if (ticksInWorld < WARMUP_TICKS) return;

		if (shot == -1) {
			shot = 0;
			apply(mc, SHOTS.get(0));
			return;
		}
		if (shot >= SHOTS.size()) return;
		if (--wait > 0) return;

		Shot s = SHOTS.get(shot);
		RTCraftClient.LOG.info("Dev capture: {} at {} FPS (render scale {}%, DLSS {})", s.name, mc.getFps(),
			dev.rtcraft.client.rt.RtConfig.renderScale(), dev.rtcraft.client.rt.RtConfig.dlssMode().key);
		Screenshot.grab(mc.gameDirectory, s.name + ".png", mc.gameRenderer.mainRenderTarget(), 1,
			msg -> RTCraftClient.LOG.info("Dev capture: {}", msg.getString()));
		shot++;
		if (shot < SHOTS.size()) {
			apply(mc, SHOTS.get(shot));
		} else {
			RtShadows.setEnabled(true);
			RtShadows.setDebugMode(0);
			dev.rtcraft.client.rt.RtConfig.setRenderScale(100);
			RTCraftClient.LOG.info("Dev capture finished, closing the game");
			mc.stop();
		}
	}

	private static void apply(Minecraft mc, Shot s) {
		RtShadows.setEnabled(s.shadows);
		RtShadows.setDebugMode(s.debug);
		if (s.command != null && s.command.startsWith("#scale:")) {
			dev.rtcraft.client.rt.RtConfig.setRenderScale(Integer.parseInt(s.command.substring(7)));
		} else if (s.command != null && s.command.startsWith("#dlss:")) {
			dev.rtcraft.client.rt.RtConfig.setDlssMode(dev.rtcraft.client.rt.Dlss.Mode.byKey(s.command.substring(6)));
		} else if ("#video".equals(s.command)) {
			VideoSettingsScreen screen = new VideoSettingsScreen(null, mc, mc.options);
			mc.setScreenAndShow(screen);
			screen.mouseScrolled(screen.width / 2.0, screen.height / 2.0, 0.0, -1000.0); // scroll to the RTCraft section at the bottom
		} else {
			command(mc, s.command);
		}
		wait = SETTLE_TICKS;
	}

	private static void command(Minecraft mc, String cmd) {
		if (cmd == null) return;
		IntegratedServer server = mc.getSingleplayerServer();
		if (server == null) return;
		server.execute(() -> server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), cmd));
	}

	private DevCapture() {}
}
