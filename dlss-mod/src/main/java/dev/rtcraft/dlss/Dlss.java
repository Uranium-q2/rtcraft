package dev.rtcraft.dlss;

import static java.lang.foreign.ValueLayout.*;


import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;

/**
 * NVIDIA DLSS Super Resolution through the small native bridge rtcraft_dlss.dll (native/dlss), called with the
 * Java FFM API. Everything here fails soft: without the DLL, a non-NVIDIA GPU or an old driver, DLSS is simply
 * reported as unavailable and the built-in upscaler is used.
 */
public final class Dlss {
	/** Quality modes, in the order shown in the settings. NGX values: 0 MaxPerf, 1 Balanced, 2 MaxQuality, 3 UltraPerformance, 5 DLAA. */
	public enum Mode {
		OFF(-1, "off"),
		QUALITY(2, "quality"),
		BALANCED(1, "balanced"),
		PERFORMANCE(0, "performance"),
		ULTRA_PERFORMANCE(3, "ultraPerformance");

		public final int ngx;
		public final String key;

		Mode(int ngx, String key) {
			this.ngx = ngx;
			this.key = key;
		}

		public static Mode byKey(String key) {
			for (Mode m : values()) if (m.key.equalsIgnoreCase(key)) return m;
			return OFF;
		}
	}

	private static final String[] FILES = {"nvngx_dlss.dll", "rtcraft_dlss.dll"};
	private static boolean loadTried;
	private static Path dir;
	private static MethodHandle hDevExt, hInit, hOptimal, hCreate, hEvaluate, hRelease, hShutdown;
	private static volatile boolean ready;
	private static String status = "not loaded";

	/** Loads the bridge (once). Returns false if it is not present or cannot be loaded. */
	public static synchronized boolean load() {
		if (loadTried) return hInit != null;
		loadTried = true;
		if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") || Boolean.getBoolean("rtcraft.noDlss")) {
			status = "not supported on this system";
			return false;
		}
		try {
			dir = findOrExtract();
			if (dir == null) {
				status = "DLSS files not bundled in this build";
				DlssClient.LOG.info("DLSS: {}", status);
				return false;
			}
			Linker linker = Linker.nativeLinker();
			SymbolLookup lib = SymbolLookup.libraryLookup(dir.resolve("rtcraft_dlss.dll"), Arena.global());
			hDevExt = linker.downcallHandle(lib.findOrThrow("rtdlss_required_device_extensions"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
			hInit = linker.downcallHandle(lib.findOrThrow("rtdlss_init"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
			hOptimal = linker.downcallHandle(lib.findOrThrow("rtdlss_optimal"),
				FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS));
			hCreate = linker.downcallHandle(lib.findOrThrow("rtdlss_create"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
			hEvaluate = linker.downcallHandle(lib.findOrThrow("rtdlss_evaluate"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS,
					JAVA_LONG, JAVA_LONG, JAVA_INT,
					JAVA_LONG, JAVA_LONG, JAVA_INT,
					JAVA_LONG, JAVA_LONG, JAVA_INT,
					JAVA_LONG, JAVA_LONG, JAVA_INT,
					JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
					JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT, JAVA_FLOAT));
			hRelease = linker.downcallHandle(lib.findOrThrow("rtdlss_release"), FunctionDescriptor.ofVoid());
			hShutdown = linker.downcallHandle(lib.findOrThrow("rtdlss_shutdown"), FunctionDescriptor.ofVoid());
			status = "loaded";
			return true;
		} catch (Throwable t) {
			status = "bridge failed to load";
			DlssClient.LOG.warn("DLSS bridge could not be loaded, DLSS unavailable", t);
			hInit = null;
			return false;
		}
	}

	private static com.mojang.renderpearl.backend.vulkan.init.FeatureSet featureSet;

	/** The optional FeatureSet with NGX's device extensions, or null when the bridge is not available. */
	public static synchronized com.mojang.renderpearl.backend.vulkan.init.FeatureSet featureSet() {
		if (featureSet == null) {
			Set<String> ext = requiredDeviceExtensions();
			if (ext.isEmpty()) return null;
			featureSet = new com.mojang.renderpearl.backend.vulkan.init.FeatureSet("RTCraft DLSS (NGX)", ext, Set.of(
				new com.mojang.renderpearl.backend.vulkan.init.VulkanFeature(
					com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")));
		}
		return featureSet;
	}

	/** Device extensions NGX needs; empty if the bridge is missing. */
	public static Set<String> requiredDeviceExtensions() {
		Set<String> out = new LinkedHashSet<>();
		if (!load()) return out;
		try (Arena a = Arena.ofConfined()) {
			MemorySegment buf = a.allocate(4096);
			int n = (int) hDevExt.invokeExact(buf, 4096);
			if (n <= 0) return out;
			for (String s : buf.getString(0, StandardCharsets.UTF_8).split("\n")) if (!s.isBlank()) out.add(s.trim());
		} catch (Throwable t) {
			DlssClient.LOG.warn("DLSS: could not query NGX extensions", t);
		}
		return out;
	}

	/** Initialises NGX on the game's device. Called once after the device exists. */
	public static void init(long instance, long physicalDevice, long device, long gipa, long gdpa) {
		if (!load()) return;
		try (Arena a = Arena.ofConfined()) {
			Path data = FabricLoader.getInstance().getGameDir().resolve("rtcraft-dlss").resolve("ngx");
			Files.createDirectories(data);
			int r = (int) hInit.invokeExact(MemorySegment.ofAddress(instance), MemorySegment.ofAddress(physicalDevice),
				MemorySegment.ofAddress(device), MemorySegment.ofAddress(gipa), MemorySegment.ofAddress(gdpa),
				wide(a, data.toString()), wide(a, dir.toString()));
			switch (r) {
				case 0 -> { ready = true; status = "ready"; }
				case 1 -> status = "this GPU does not support DLSS";
				case 2 -> status = "the graphics driver is too old for DLSS";
				default -> status = String.format("NGX init failed (0x%08X)", r);
			}
			DlssClient.LOG.info("DLSS: {}", status);
		} catch (Throwable t) {
			status = "NGX init crashed";
			DlssClient.LOG.warn("DLSS init failed", t);
		}
	}

	public static boolean ready() {
		return ready;
	}

	public static String status() {
		return status;
	}

	/** Render size DLSS wants for this output and mode, as {w, h}; null on failure. */
	public static int[] optimal(int outW, int outH, Mode mode) {
		if (!ready) return null;
		try (Arena a = Arena.ofConfined()) {
			MemorySegment w = a.allocate(JAVA_INT), h = a.allocate(JAVA_INT);
			int r = (int) hOptimal.invokeExact(outW, outH, mode.ngx, w, h);
			if (r != 0) return null;
			return new int[] {w.get(JAVA_INT, 0), h.get(JAVA_INT, 0)};
		} catch (Throwable t) {
			return null;
		}
	}

	public static int create(long cmd, int rw, int rh, int ow, int oh, Mode mode, int flags) {
		try {
			return (int) hCreate.invokeExact(MemorySegment.ofAddress(cmd), rw, rh, ow, oh, mode.ngx, flags);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static int evaluate(long cmd, long colorImg, long colorView, int colorFmt, long depthImg, long depthView, int depthFmt,
			long mvImg, long mvView, int mvFmt, long outImg, long outView, int outFmt, int rw, int rh, int ow, int oh,
			float jx, float jy, float mvx, float mvy, boolean reset, float frameMs) {
		try {
			return (int) hEvaluate.invokeExact(MemorySegment.ofAddress(cmd), colorImg, colorView, colorFmt, depthImg, depthView, depthFmt,
				mvImg, mvView, mvFmt, outImg, outView, outFmt, rw, rh, ow, oh, jx, jy, mvx, mvy, reset ? 1 : 0, frameMs);
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
	}

	public static void release() {
		try {
			if (hRelease != null) hRelease.invokeExact();
		} catch (Throwable ignored) {
			// nothing to do
		}
	}

	public static void shutdown() {
		try {
			if (ready) hShutdown.invokeExact();
		} catch (Throwable ignored) {
			// nothing to do
		}
		ready = false;
	}

	private static MemorySegment wide(Arena a, String s) {
		byte[] b = (s + "\0").getBytes(StandardCharsets.UTF_16LE);
		MemorySegment m = a.allocate(b.length);
		m.copyFrom(MemorySegment.ofArray(b));
		return m;
	}

	/** A folder holding both DLLs: -Drtcraft.nativeDir, or extracted from the mod jar into .minecraft/rtcraft-dlss/natives. */
	private static Path findOrExtract() throws IOException {
		String prop = System.getProperty("rtcraft.nativeDir");
		if (prop != null) {
			Path p = Path.of(prop);
			return hasAll(p) ? p : null;
		}
		Path target = FabricLoader.getInstance().getGameDir().resolve("rtcraft-dlss").resolve("natives");
		for (String f : FILES) {
			try (InputStream in = Dlss.class.getResourceAsStream("/natives/windows-x64/" + f)) {
				if (in == null) return null;
				Files.createDirectories(target);
				Path dst = target.resolve(f);
				byte[] data = in.readAllBytes();
				if (!Files.isRegularFile(dst) || Files.size(dst) != data.length) {
					try {
						Files.write(dst, data);
					} catch (IOException locked) {
						// the DLL is loaded by another running game: keep the existing copy
						if (!Files.isRegularFile(dst)) throw locked;
					}
				}
			}
		}
		return target;
	}

	private static boolean hasAll(Path p) {
		for (String f : FILES) if (!Files.isRegularFile(p.resolve(f))) return false;
		return true;
	}

	private Dlss() {}
}
