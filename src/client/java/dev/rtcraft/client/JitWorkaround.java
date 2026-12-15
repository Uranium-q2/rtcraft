package dev.rtcraft.client;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.management.MBeanServer;
import javax.management.ObjectName;

/**
 * JDK 25's C2 compiler crashes (EXCEPTION_ACCESS_VIOLATION in jvm.dll) when it recompiles
 * {@code GameRenderer.renderLevel} with RTCraft's hooks inlined, typically when the game shuts down. Keeping that
 * single method out of C2 avoids it; the method runs once per frame and everything it calls is still compiled by
 * C2, so this costs no measurable performance. Applied through a compiler directive (the same as
 * {@code jcmd Compiler.directives_add}), so players need no extra JVM flags.
 */
final class JitWorkaround {
	static void apply() {
		if (Boolean.getBoolean("rtcraft.noJitWorkaround")) return;
		try {
			Path file = Files.createTempFile("rtcraft-c2", ".json");
			Files.writeString(file, """
				[{ match: "net/minecraft/client/renderer/GameRenderer.renderLevel", c2: { Exclude: true } }]
				""");
			file.toFile().deleteOnExit();
			MBeanServer server = ManagementFactory.getPlatformMBeanServer();
			Object out = server.invoke(new ObjectName("com.sun.management:type=DiagnosticCommand"), "compilerDirectivesAdd",
				new Object[] {new String[] {file.toString()}}, new String[] {String[].class.getName()});
			RTCraftClient.LOG.info("RTCraft: C2 workaround for GameRenderer.renderLevel active {}", out == null ? "" : out.toString().trim());
		} catch (Throwable t) {
			RTCraftClient.LOG.warn("RTCraft: could not add the C2 compiler workaround ({})", t.toString());
		}
	}

	private JitWorkaround() {}
}
