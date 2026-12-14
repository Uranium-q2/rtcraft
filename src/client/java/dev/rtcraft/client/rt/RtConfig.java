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
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("rtcraft.properties");

	private static volatile boolean enabled = true;
	private static volatile boolean water = true;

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
	}

	/** Master switch for all RTCraft graphics (toggled in game with the RTCraft key, K by default). */
	public static boolean enabled() {
		return enabled;
	}

	/** Ray traced water reflections. */
	public static boolean water() {
		return water;
	}

	public static void setEnabled(boolean on) {
		enabled = on;
		save();
	}

	public static void setWater(boolean on) {
		water = on;
		save();
	}

	private static void save() {
		Properties p = new Properties();
		p.setProperty("enabled", Boolean.toString(enabled));
		p.setProperty("water", Boolean.toString(water));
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
