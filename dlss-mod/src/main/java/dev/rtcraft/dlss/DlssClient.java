package dev.rtcraft.dlss;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** RTCraft DLSS: DLSS Super Resolution for vanilla Minecraft, without RTCraft's ray tracing. */
public final class DlssClient implements ClientModInitializer {
	public static final Logger LOG = LoggerFactory.getLogger("RTCraft DLSS");

	/** False when RTCraft is installed: it has DLSS built in, so this mod stays out of the way. */
	public static boolean active() {
		return !FabricLoader.getInstance().isModLoaded("rtcraft");
	}

	@Override
	public void onInitializeClient() {
		if (!active()) {
			LOG.info("RTCraft is installed and has DLSS built in: RTCraft DLSS stays off");
			return;
		}
		jitWorkaround();
	}

	/**
	 * JDK 25's C2 compiler can crash recompiling {@code GameRenderer.renderLevel} with our hooks inlined; keep that one
	 * method out of C2 (it runs once per frame, so this costs nothing measurable).
	 */
	private static void jitWorkaround() {
		if (Boolean.getBoolean("rtcraft.noJitWorkaround")) return;
		try {
			Path file = Files.createTempFile("rtcraft-dlss-c2", ".json");
			Files.writeString(file, """
				[{ match: "net/minecraft/client/renderer/GameRenderer.renderLevel", c2: { Exclude: true } }]
				""");
			file.toFile().deleteOnExit();
			MBeanServer server = ManagementFactory.getPlatformMBeanServer();
			server.invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "compilerDirectivesAdd",
				new Object[] {new String[] {file.toString()}}, new String[] {String[].class.getName()});
		} catch (Throwable t) {
			LOG.warn("Could not add the C2 compiler workaround ({})", t.toString());
		}
	}
}
