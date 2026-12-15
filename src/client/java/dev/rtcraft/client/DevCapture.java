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
		// global illumination: a sunlit red wall and white floor next to a roofed, shaded corner
		SHOTS.add(new Shot("rtcraft-m-gi-on", "time set 6000", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-on", "fill 60 120 -40 76 120 -22 white_concrete", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-on", "fill 60 121 -22 76 128 -22 red_wool", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-on", "fill 60 126 -40 76 126 -31 stone", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-on", "fill 60 121 -40 60 125 -31 stone", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-on", "tp @p 74.5 122.5 -39.5 30 12", true, 0));
		SHOTS.add(new Shot("rtcraft-m-gi-view", null, true, 6));
		SHOTS.add(new Shot("rtcraft-m-gi-off", "#gi:false", true, 0));
		SHOTS.add(new Shot("rtcraft-l-underwater", "#gi:true", true, 0));
		// sun shafts: low sun behind the autumn forest
		SHOTS.add(new Shot("rtcraft-o-shafts", "time set 11800", true, 0));
		SHOTS.add(new Shot("rtcraft-o-shafts", "tp @p 11.5 80 -30.5 90 -6", true, 0));
		// rays around the sun in the middle of the day: open sky, then behind trees
		SHOTS.add(new Shot("rtcraft-o-sunrays-day", "time set 9000", true, 0));
		SHOTS.add(new Shot("rtcraft-o-sunrays-day", "tp @p 11.5 80 -30.5 90 -38", true, 0));
		SHOTS.add(new Shot("rtcraft-o-sunrays-trees", "time set 11000", true, 0));
		SHOTS.add(new Shot("rtcraft-o-sunrays-trees", "tp @p -6.5 66 -27.5 90 -14", true, 0));
		SHOTS.add(new Shot("rtcraft-o-sunrays-behind", "time set 11500", true, 0));
		SHOTS.add(new Shot("rtcraft-o-sunrays-behind", "tp @p -12.5 64 -29.5 90 -8", true, 0));
		SHOTS.add(new Shot("rtcraft-o-shafts-morning", "time set 300", true, 0));
		SHOTS.add(new Shot("rtcraft-o-shafts-morning", "tp @p -20.5 80 -40.5 -90 -6", true, 0));
		// coloured lights in a dark stone hall, torch in hand
		String[] room = {"time set 18000", "fill 0 140 -84 16 146 -66 stone hollow", "setblock 2 141 -82 torch",
			"setblock 8 141 -83 soul_lantern", "setblock 14 141 -82 copper_torch", "setblock 14 141 -74 redstone_torch",
			"setblock 2 141 -74 sea_lantern", "setblock 8 141 -76 magma_block", "setblock 5 141 -83 amethyst_cluster",
			"fill 8 140 -77 8 140 -75 stone", "item replace entity @p weapon.mainhand with torch",
			"tp @p 8.5 141.2 -67.5 180 12"};
		for (String c : room) SHOTS.add(new Shot("rtcraft-p-lights", c, true, 0));
		SHOTS.add(new Shot("rtcraft-p-lights-nohand", "item replace entity @p weapon.mainhand with air", true, 0));
		SHOTS.add(new Shot("rtcraft-p-lights-vanilla", null, false, 0));
		// night outdoors: moonlight shadows should be faint
		SHOTS.add(new Shot("rtcraft-r-night", "time set 18000", true, 0));
		SHOTS.add(new Shot("rtcraft-r-night", "tp @p 11.5 93 -41.5 270 35", true, 0));
		SHOTS.add(new Shot("rtcraft-r-night-vanilla", null, false, 0));
		// the moon rising in the east (night time, moon about 22 degrees up)
		SHOTS.add(new Shot("rtcraft-q-moon", "time set 13500", true, 0));
		SHOTS.add(new Shot("rtcraft-q-moon", "tp @p 11.5 93 -41.5 -90 -20", true, 0));
		SHOTS.add(new Shot("rtcraft-n-pack-warm", "time set 6000", true, 0));
		SHOTS.add(new Shot("rtcraft-n-pack-warm", "#pack:rtcraft:shader_warm_film:true", true, 0));
		SHOTS.add(new Shot("rtcraft-n-pack-warm", "tp @p 11.5 78 -30.5 0 14", true, 0));
		SHOTS.add(new Shot("rtcraft-n-pack-off", "#pack:rtcraft:shader_warm_film:false", true, 0));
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
		// stained glass: morning sun through red, yellow and blue windows into a roofed stone room
		String[] glass = {"time set 2500", "fill 100 120 -62 112 127 -48 stone hollow",
			// left: stained glass blocks, middle: panes of the same colour, right: a plain glass pane
			"fill 112 122 -60 112 125 -58 red_stained_glass", "fill 112 122 -56 112 125 -54 red_stained_glass_pane",
			"fill 112 122 -52 112 125 -50 glass_pane",
			// a skylight of coloured glass blocks in the ceiling, 7 blocks above the floor
			"fill 104 127 -57 105 127 -54 lime_stained_glass", "fill 106 127 -57 107 127 -54 magenta_stained_glass",
			"tp @p 102.5 122 -55.5 -90 28"};
		for (String c : glass) SHOTS.add(new Shot("rtcraft-t-glass", c, true, 0));
		SHOTS.add(new Shot("rtcraft-t-glass-vanilla", null, false, 0));
		// the view through glass and water, at the render scale people play with (DLSS performance): whatever is behind
		// the glass must look like it does without the glass, only tinted (no shadow of the pane, no dots on it)
		String[] view = {"#dlss:performance", "time set 2500", "fill 5 92 -38 18 96 -38 air",
			"fill 5 92 -38 7 96 -38 red_stained_glass", "fill 8 92 -38 10 96 -38 light_blue_stained_glass",
			"fill 13 92 -38 15 96 -38 lime_stained_glass_pane", "fill 16 92 -38 18 96 -38 glass",
			"tp @p 11.5 92.5 -42.5 0 22"};
		for (String c : view) SHOTS.add(new Shot("rtcraft-u-view-glass", c, true, 0));
		SHOTS.add(new Shot("rtcraft-u-view-open", "fill 5 92 -38 18 96 -38 air", true, 0));
		SHOTS.add(new Shot("rtcraft-v-under-up", "tp @p 32.5 128 -58.5 45 -50", true, 0));
		SHOTS.add(new Shot("rtcraft-v-under-glass", "fill 26 124 -54 38 130 -54 yellow_stained_glass", true, 0));
		SHOTS.add(new Shot("rtcraft-v-under-glass", "tp @p 32.5 126 -58.5 0 5", true, 0));
		SHOTS.add(new Shot("rtcraft-v-under-glass-out", "fill 26 124 -54 38 130 -54 water", true, 0));
		SHOTS.add(new Shot("rtcraft-v-over-water-glass", "fill 26 138 -66 38 138 -54 magenta_stained_glass", true, 0));
		SHOTS.add(new Shot("rtcraft-v-over-water-glass", "tp @p 32.5 141 -67.5 0 45", true, 0));
		SHOTS.add(new Shot("rtcraft-v-over-water-glass-off", "fill 26 138 -66 38 138 -54 air", true, 0));
		// blocks that are not full cubes: every one needs a shadow of its own shape
		// the sea through clear, lime and blue glass, up to the horizon: the water must look the same as beside the glass
		String[] sea = {"time set 2500", "fill 5 93 -46 8 98 -46 glass", "fill 9 93 -46 12 98 -46 lime_stained_glass",
			"fill 13 93 -46 16 98 -46 blue_stained_glass", "tp @p 11.5 93 -41.5 180 14"};
		SHOTS.add(new Shot("rtcraft-y-sea-glass", "effect clear @p", true, 0));
		for (String c : sea) SHOTS.add(new Shot("rtcraft-y-sea-glass", c, true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-open", "fill 5 93 -46 16 98 -46 air", true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-night", "time set 18000", true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-night-nv", "effect give @p night_vision 30 0 true", true, 0));
		// an island right on the edge of the traced area: the sea behind it keeps its colour
		SHOTS.add(new Shot("rtcraft-y-sea-island-nv", "fill -30 60 -182 40 66 -160 sand", true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-island-day", "time set 2500", true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-day-nv", "fill -30 60 -182 40 66 -160 water", true, 0));
		SHOTS.add(new Shot("rtcraft-y-sea-day", "effect clear @p", true, 0));
		// another mod's shader pack turned on and off again: the picture must be plain vanilla, then the same as before
		for (String c : new String[] {"time set 2500", "fill 5 93 -46 8 98 -46 glass", "#dlss:performance"}) SHOTS.add(new Shot("rtcraft-y-other-before", c, true, 0));
		for (String c : new String[] {"#iris:true", null, null, null}) SHOTS.add(new Shot("rtcraft-y-other-on", c, true, 0));
		for (String c : new String[] {"#iris:false", null, null, null, null}) SHOTS.add(new Shot("rtcraft-y-other-after", c, true, 0));
		for (String c : new String[] {"#dlss:off", "fill 5 93 -46 8 98 -46 air"}) SHOTS.add(new Shot("rtcraft-y-other-clean", c, true, 0));
		// waves must go on under platforms: one on the water, one 3 blocks above it, one high up
		String[] pier = {"effect clear @p", "time set 2500", "fill 0 63 -112 8 63 -100 oak_planks", "fill 12 66 -112 20 66 -100 stone",
			"fill 24 100 -112 32 100 -100 stone", "tp @p 14 66.5 -90 180 12"};
		for (String c : pier) SHOTS.add(new Shot("rtcraft-y-pier", c, true, 0));
		SHOTS.add(new Shot("rtcraft-y-pier-mask", null, true, 4));
		// mobs in the RT: shadows by day and by lantern light, reflections in glass, water and ice, the player included
		String[] mobs = {"gamemode creative @p", "effect clear @p", "time set 3500", "fill 60 160 -60 78 168 -44 air", "fill 60 160 -60 78 160 -44 white_concrete",
			"fill 63 160 -50 68 160 -46 packed_ice", "fill 69 160 -50 70 160 -46 blue_ice", "fill 71 160 -50 76 160 -46 ice",
			"fill 64 161 -57 74 164 -57 glass", "fill 70 161 -57 74 164 -57 black_stained_glass",
			"summon cow 66 161 -53 {NoAI:1b,Rotation:[150f,0f]}", "summon zombie 69 161 -54 {NoAI:1b,Rotation:[20f,0f],equipment:{head:{id:\"golden_helmet\",count:1},mainhand:{id:\"iron_sword\",count:1}}}",
			"summon sheep 72 161 -52 {NoAI:1b,Rotation:[60f,0f]}", "item replace entity @p weapon.mainhand with diamond_sword",
			"tp @p 69.5 161 -48.5 180 12"};
		for (String c : mobs) SHOTS.add(new Shot("rtcraft-y-mobs", c, true, 0));
		// looking down at one's own feet: only a soft shadow there, no black box
		SHOTS.add(new Shot("rtcraft-y-mobs-feet", "tp @p 69.5 161 -51.5 200 88", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-ice", "tp @p 69.5 161 -44.5 180 35", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-mask", null, true, 1));
		SHOTS.add(new Shot("rtcraft-y-mobs-mirror", "tp @p 71.5 161 -55.2 180 0", true, 0));
		// things that are only behind the player, in dark glass: their textures and light must be right
		for (String c : new String[] {"fill 64 161 -46 66 163 -46 bricks", "fill 68 161 -46 70 163 -46 oak_log", "fill 72 161 -46 73 162 -46 grass_block",
			"setblock 75 161 -46 chest", "setblock 67 161 -46 glowstone", "tp @p 70.5 161 -54.5 180 0"}) SHOTS.add(new Shot("rtcraft-y-mobs-behind", c, true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-night", "time set 18000", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-behind-night", null, true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-night", "setblock 70 161 -51 lantern", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-night", "tp @p 69.5 163 -45.5 180 25", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-nv", "effect give @p night_vision 30 0 true", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-nv-near", "tp @p 66.5 161 -56.2 180 10", true, 0));
		SHOTS.add(new Shot("rtcraft-y-mobs-nv-near2", "tp @p 71.5 161 -56.2 160 30", true, 0));
		for (String c : new String[] {"gamemode spectator @p", "effect clear @p", "kill @e[type=!player,distance=..40]", "fill 60 160 -60 78 168 -44 air",
			"item replace entity @p weapon.mainhand with air"}) SHOTS.add(new Shot("rtcraft-y-mobs-clean", c, true, 0));
		String[] parts = {"time set 2500", "fill 60 140 -60 78 140 -44 white_concrete", "setblock 62 141 -56 stone_slab",
			"setblock 64 141 -56 oak_stairs", "fill 66 141 -56 68 141 -56 oak_fence", "setblock 70 141 -56 chest",
			"fill 72 141 -56 74 142 -56 iron_bars", "setblock 62 141 -51 oak_door[half=lower]", "setblock 62 142 -51 oak_door[half=upper]",
			"setblock 64 141 -51 oak_trapdoor[open=true]", "setblock 66 141 -51 lantern", "setblock 68 141 -51 anvil",
			"setblock 70 141 -51 snow[layers=3]", "fill 72 141 -51 74 141 -51 cobblestone_wall", "tp @p 68.5 145 -44.5 180 32"};
		for (String c : parts) SHOTS.add(new Shot("rtcraft-w-parts", c, true, 0));
		SHOTS.add(new Shot("rtcraft-w-parts-mask", null, true, 1));
		SHOTS.add(new Shot("rtcraft-w-parts-vanilla", null, false, 0));
		// blocks from another mod (src/testmod): table and lattice shadows, teal light patch, violet lamp at night
		String[] mod = {"fill 60 141 -60 78 146 -44 air", "setblock 64 141 -55 rtcraft_testmod:table", "fill 67 141 -55 67 142 -55 rtcraft_testmod:lattice",
			"fill 70 141 -55 72 143 -55 rtcraft_testmod:teal_glass", "setblock 75 141 -55 rtcraft_testmod:violet_lamp"};
		for (String c : mod) SHOTS.add(new Shot("rtcraft-x-mod-day", c, true, 0));
		SHOTS.add(new Shot("rtcraft-x-mod-night", "time set 18000", true, 0));
		// LabPBR resource pack (run/resourcepacks/PrettyRealisticPBR.zip, if present)
		SHOTS.add(new Shot("rtcraft-s-pbr-load", "#dlss:quality", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-load", "#pack:file/PrettyRealisticPBR.zip:true", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-load2", null, true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-load3", null, true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-day", "time set 6000", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-day", "tp @p 11.5 93 -41.5 0 35", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-room", "time set 18000", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-room", "item replace entity @p weapon.mainhand with torch", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-room", "tp @p 8.5 141.2 -67.5 180 12", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-rain", "time set 6000", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-rain", "weather rain", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-rain", "tp @p 11.5 93 -41.5 0 35", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-rain2", null, true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-off", "weather clear", true, 0));
		SHOTS.add(new Shot("rtcraft-s-pbr-off", "#pack:file/PrettyRealisticPBR.zip:false", true, 0));
		// remove the test builds again, so they do not hang over the test world (and shade it) when it is played
		String[] clean = {"fill 19 111 -71 45 134 -45 air", "fill 60 120 -40 76 128 -22 air", "fill 0 120 -60 12 126 -48 air",
			"fill 0 140 -84 16 146 -66 air", "fill 100 120 -62 112 127 -48 air",
			"fill 60 140 -60 78 146 -44 air"};
		for (String c : clean) SHOTS.add(new Shot("rtcraft-z-clean", c, true, 0));
		SHOTS.add(new Shot("rtcraft-g-settings", "#video", true, 0));
		SHOTS.add(new Shot("rtcraft-z-end", null, true, 0)); // lets the settings screenshot finish writing
		// quick runs: run/capture-only.txt lists shot name prefixes (one per line) to keep
		java.nio.file.Path only = java.nio.file.Path.of("capture-only.txt");
		if (java.nio.file.Files.isRegularFile(only)) {
			try {
				List<String> keep = java.nio.file.Files.readAllLines(only).stream().map(String::trim).filter(l -> !l.isEmpty()).toList();
				SHOTS.removeIf(sh -> !sh.name.equals("rtcraft-z-end") && !sh.name.equals("rtcraft-z-clean") && keep.stream().noneMatch(sh.name::startsWith));
			} catch (java.io.IOException e) {
				RTCraftClient.LOG.warn("Dev capture: cannot read {}", only, e);
			}
		}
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
		} else if (s.command != null && s.command.startsWith("#pack:")) {
			String arg = s.command.substring(6);
			int i = arg.lastIndexOf(':');
			dev.rtcraft.client.rt.RtPacks.setEnabled(arg.substring(0, i), Boolean.parseBoolean(arg.substring(i + 1)));
		} else if (s.command != null && s.command.startsWith("#iris:")) {
			try { // the stand-in from src/testmod
				Class.forName("net.irisshaders.iris.api.v0.IrisApi").getField("packInUse").setBoolean(null, Boolean.parseBoolean(s.command.substring(6)));
			} catch (ReflectiveOperationException e) {
				RTCraftClient.LOG.warn("Dev capture: no Iris stand-in", e);
			}
		} else if (s.command != null && s.command.startsWith("#gi:")) {
			dev.rtcraft.client.rt.RtConfig.setGi(Boolean.parseBoolean(s.command.substring(4)));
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
