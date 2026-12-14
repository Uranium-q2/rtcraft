package dev.rtcraft.client.rt;

import dev.rtcraft.client.RTCraftClient;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;

/** Player-facing switches, saved to config/rtcraft.properties. */
public final class RtConfig {
	/**
	 * The one "Shaders" switch players see: each level turns a set of effects on and decides how many rays are
	 * traced per pixel. OFF turns RTCraft's graphics off (vanilla look, DLSS and render scale still work).
	 */
	public enum Quality {
		//     key       shadow ao gi shafts water  gi     cinematic
		OFF("off",       2, 1, 0, 6,  false, false, false),
		LOW("low",       2, 1, 0, 6,  true,  false, false),
		MEDIUM("medium", 4, 2, 1, 10, true,  true,  true),
		HIGH("high",     6, 3, 2, 16, true,  true,  true),
		ULTRA("ultra",   10, 4, 4, 24, true, true,  true);

		public final String key;
		public final int shadowRays, aoRays, giRays, shaftSteps;
		public final boolean water, gi, cinematic;

		Quality(String key, int shadowRays, int aoRays, int giRays, int shaftSteps, boolean water, boolean gi, boolean cinematic) {
			this.key = key;
			this.shadowRays = shadowRays;
			this.aoRays = aoRays;
			this.giRays = giRays;
			this.shaftSteps = shaftSteps;
			this.water = water;
			this.gi = gi;
			this.cinematic = cinematic;
		}

		public static Quality byKey(String key) {
			for (Quality q : values()) if (q.key.equals(key)) return q;
			return HIGH;
		}
	}

	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("rtcraft.properties");

	private static volatile boolean enabled = true;
	private static volatile boolean water = true;
	private static volatile boolean cinematic = true;
	private static volatile boolean customSky = true;
	private static volatile boolean gi = true;
	private static volatile Quality quality = Quality.HIGH;
	private static volatile int renderScale = 100;
	private static volatile float sharpness = 0.6f;
	private static volatile Dlss.Mode dlssMode = Dlss.Mode.PERFORMANCE;

	static {
		Properties p = new Properties();
		if (Files.isRegularFile(FILE)) {
			try (Reader r = Files.newBufferedReader(FILE)) {
				p.load(r);
			} catch (IOException e) {
				RTCraftClient.LOG.warn("Could not read {}", FILE, e);
			}
		}
		enabled = Boolean.parseBoolean(p.getProperty("enabled", "true"));
		water = Boolean.parseBoolean(p.getProperty("water", "true"));
		cinematic = Boolean.parseBoolean(p.getProperty("cinematic", "true"));
		customSky = Boolean.parseBoolean(p.getProperty("sky", "true"));
		gi = Boolean.parseBoolean(p.getProperty("gi", "true"));
		quality = Quality.byKey(p.getProperty("quality", Quality.HIGH.key));
		dlssMode = Dlss.Mode.byKey(p.getProperty("dlss", Dlss.Mode.PERFORMANCE.key));
		try {
			renderScale = Math.clamp(Integer.parseInt(p.getProperty("renderScale", "100")), 33, 100);
			sharpness = Math.clamp(Float.parseFloat(p.getProperty("sharpness", "0.6")), 0f, 1f);
		} catch (NumberFormatException ignored) {
			// keep the defaults
		}
	}

	/** Master switch for all RTCraft graphics (toggled in game with the RTCraft key, K by default). */
	public static boolean enabled() {
		return enabled;
	}

	/** Ray traced water reflections. */
	public static boolean water() {
		return water;
	}

	/** Bloom, colour grading and sun glow. */
	public static boolean cinematic() {
		return cinematic;
	}

	public static void setCinematic(boolean on) {
		cinematic = on;
		save();
	}

	/** Own sky: gradient, round sun and moon, stars, soft clouds. */
	public static boolean customSky() {
		return customSky;
	}

	public static void setCustomSky(boolean on) {
		customSky = on;
		save();
	}

	/** Ray tracing quality preset (rays per pixel for shadows, AO, GI and light shafts). */
	public static Quality quality() {
		return quality;
	}

	/** Sets the shader level and every switch it controls. */
	public static void setQuality(Quality q) {
		quality = q;
		enabled = q != Quality.OFF;
		cinematic = q.cinematic;
		customSky = q != Quality.OFF;
		gi = q.gi;
		if (water != q.water) {
			water = q.water;
			RtPacks.setEnabled(RtPacks.CLEAR_WATER, q.water);
		}
		save();
	}

	/** Ray traced global illumination: one bounce of sunlight. */
	public static boolean gi() {
		return gi;
	}

	public static void setGi(boolean on) {
		gi = on;
		save();
	}

	/** Percentage of the window resolution the level is rendered at (100 = native). */
	public static int renderScale() {
		return renderScale;
	}

	public static void setRenderScale(int percent) {
		renderScale = Math.clamp(percent, 33, 100);
		save();
	}

	/** DLSS quality mode; OFF uses the render scale slider and the built-in upscaler. */
	public static Dlss.Mode dlssMode() {
		return dlssMode;
	}

	public static void setDlssMode(Dlss.Mode mode) {
		dlssMode = mode;
		save();
	}

	/** Sharpening applied by the upscaler, 0..1. */
	public static float sharpness() {
		return sharpness;
	}

	public static void setEnabled(boolean on) {
		enabled = on;
		save();
	}

	public static void setWater(boolean on) {
		water = on;
		save();
		RtPacks.setEnabled(RtPacks.CLEAR_WATER, on);
	}

	private static void save() {
		Properties p = new Properties();
		p.setProperty("enabled", Boolean.toString(enabled));
		p.setProperty("water", Boolean.toString(water));
		p.setProperty("cinematic", Boolean.toString(cinematic));
		p.setProperty("sky", Boolean.toString(customSky));
		p.setProperty("gi", Boolean.toString(gi));
		p.setProperty("quality", quality.key);
		p.setProperty("renderScale", Integer.toString(renderScale));
		p.setProperty("sharpness", Float.toString(sharpness));
		p.setProperty("dlss", dlssMode.key);
		try {
			Files.createDirectories(FILE.getParent());
			try (Writer w = Files.newBufferedWriter(FILE)) {
				p.store(w, "RTCraft settings");
			}
		} catch (IOException e) {
			RTCraftClient.LOG.warn("Could not save {}", FILE, e);
		}
	}

	private RtConfig() {}
}
