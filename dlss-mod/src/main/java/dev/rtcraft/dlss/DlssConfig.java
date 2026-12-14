package dev.rtcraft.dlss;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import net.fabricmc.loader.api.FabricLoader;

/** The DLSS mode, saved to config/rtcraft-dlss.properties. */
public final class DlssConfig {
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("rtcraft-dlss.properties");
	private static volatile Dlss.Mode mode = Dlss.Mode.QUALITY;

	static {
		Properties p = new Properties();
		if (Files.isRegularFile(FILE)) {
			try (Reader r = Files.newBufferedReader(FILE)) {
				p.load(r);
			} catch (IOException e) {
				DlssClient.LOG.warn("Could not read {}", FILE, e);
			}
		}
		mode = Dlss.Mode.byKey(p.getProperty("dlss", Dlss.Mode.QUALITY.key));
	}

	public static Dlss.Mode mode() {
		return mode;
	}

	public static void setMode(Dlss.Mode m) {
		mode = m;
		Properties p = new Properties();
		p.setProperty("dlss", m.key);
		try {
			Files.createDirectories(FILE.getParent());
			try (Writer w = Files.newBufferedWriter(FILE)) {
				p.store(w, "RTCraft DLSS settings");
			}
		} catch (IOException e) {
			DlssClient.LOG.warn("Could not save {}", FILE, e);
		}
	}

	private DlssConfig() {}
}
