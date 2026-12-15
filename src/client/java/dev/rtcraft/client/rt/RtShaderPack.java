package dev.rtcraft.client.rt;

import dev.rtcraft.client.RTCraftClient;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.reloader.SimpleReloadListener;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * RTCraft shader packs: ordinary resource packs with an {@code assets/rtcraft/shaderpack/} folder. They run on top
 * of RTCraft's own pipeline (ray traced shadows, GI, water, DLSS...) and change how it looks:
 *
 * <ul>
 *   <li>{@code settings.properties}: numbers and colours, turned into GLSL {@code #define}s (see docs/shaderpacks.md),
 *       plus a few values the mod passes in itself ({@code bloom}, {@code aoStrength}, {@code giStrength});</li>
 *   <li>{@code common.glsl}: helper functions available to every hook;</li>
 *   <li>{@code grade.glsl}, {@code sky.glsl}, {@code surface.glsl}, {@code water.glsl}: replace one hook function each.</li>
 * </ul>
 *
 * The top-most pack that has a file wins for that file. A pack that fails to compile is dropped and the built-in look
 * comes back, with a chat message.
 */
public final class RtShaderPack {
	/** Hook files a pack may provide, in the order they are inserted. */
	public static final List<String> HOOKS = List.of("common", "grade", "sky", "surface", "water");
	private static final String DIR = "shaderpack/";
	private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,40}");
	private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?([eE]-?\\d+)?");
	/** Settings read on the Java side; everything else becomes a #define. */
	private static final List<String> JAVA_SIDE = List.of("bloom", "aoStrength", "giStrength");

	public record State(String name, Map<String, String> defines, Map<String, String> hooks, Map<String, Float> numbers) {
		static final State BUILT_IN = new State(null, Map.of(), Map.of(), Map.of());

		public boolean builtIn() {
			return this.name == null;
		}
	}

	private static volatile State state = State.BUILT_IN;
	private static volatile int generation;
	private static volatile String rejected;

	public static void register() {
		ResourceLoader.get(PackType.CLIENT_RESOURCES).registerReloadListener(
			Identifier.fromNamespaceAndPath("rtcraft", "shaderpack"),
			new SimpleReloadListener<State>() {
				@Override
				protected State prepare(PreparableReloadListener.SharedState shared) {
					return load(shared.resourceManager());
				}

				@Override
				protected void apply(State loaded, PreparableReloadListener.SharedState shared) {
					EntityAccel.resourcesReloaded();
					if (!loaded.equals(state) || rejected != null) {
						state = loaded;
						rejected = null;
						generation++;
						if (!loaded.builtIn()) {
							RTCraftClient.LOG.info("RTCraft shader pack: {} ({} hooks, {} settings)", loaded.name(),
								loaded.hooks().size(), loaded.defines().size() + loaded.numbers().size());
						}
					}
				}
			});
	}

	static State load(ResourceManager rm) {
		Map<String, String> hooks = new LinkedHashMap<>();
		Map<String, String> defines = new TreeMap<>();
		Map<String, Float> numbers = new TreeMap<>();
		List<String> names = new ArrayList<>();
		for (String hook : HOOKS) {
			Optional<Resource> r = rm.getResource(Identifier.fromNamespaceAndPath("rtcraft", DIR + hook + ".glsl"));
			if (r.isEmpty()) continue;
			try {
				hooks.put(hook, r.get().readAllAsString());
				addName(names, r.get());
			} catch (IOException e) {
				RTCraftClient.LOG.warn("RTCraft shader pack: could not read {}.glsl", hook, e);
			}
		}
		Optional<Resource> settings = rm.getResource(Identifier.fromNamespaceAndPath("rtcraft", DIR + "settings.properties"));
		if (settings.isPresent()) {
			Properties p = new Properties();
			try (Reader in = settings.get().openAsReader()) {
				p.load(in);
				addName(names, settings.get());
			} catch (IOException e) {
				RTCraftClient.LOG.warn("RTCraft shader pack: could not read settings.properties", e);
			}
			for (String key : p.stringPropertyNames()) {
				String value = p.getProperty(key).trim();
				if (!KEY.matcher(key).matches()) {
					RTCraftClient.LOG.warn("RTCraft shader pack: ignoring setting with a bad name: {}", key);
					continue;
				}
				if (JAVA_SIDE.contains(key)) {
					if (NUMBER.matcher(value).matches()) numbers.put(key, Float.parseFloat(value));
					else RTCraftClient.LOG.warn("RTCraft shader pack: {} must be a number, got {}", key, value);
					continue;
				}
				String glsl = toGlsl(value);
				if (glsl == null) {
					RTCraftClient.LOG.warn("RTCraft shader pack: {} must be a number or 3 numbers (r, g, b), got {}", key, value);
					continue;
				}
				defines.put("RT_" + key.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(java.util.Locale.ROOT), glsl);
			}
		}
		if (hooks.isEmpty() && defines.isEmpty() && numbers.isEmpty()) return State.BUILT_IN;
		return new State(String.join(" + ", names), Map.copyOf(defines), Map.copyOf(hooks), Map.copyOf(numbers));
	}

	private static void addName(List<String> names, Resource r) {
		String id = r.sourcePackId();
		if (id.startsWith("file/")) id = id.substring(5);
		if (!names.contains(id)) names.add(id);
	}

	/** "0.8" -> "0.8", "1, 0.5, 0.2" -> "vec3(1.0, 0.5, 0.2)", anything else -> null. */
	static String toGlsl(String value) {
		String[] parts = value.split("\\s*,\\s*");
		if (parts.length != 1 && parts.length != 3) return null;
		StringBuilder sb = new StringBuilder();
		for (String s : parts) {
			if (!NUMBER.matcher(s).matches()) return null;
			if (!sb.isEmpty()) sb.append(", ");
			float f = Float.parseFloat(s);
			sb.append(Float.toString(f)); // always has a dot: valid GLSL float
		}
		return parts.length == 1 ? sb.toString() : "vec3(" + sb + ")";
	}

	public static State state() {
		return state;
	}

	public static int generation() {
		return generation;
	}

	/** A Java-side setting from the active pack, or the default. */
	public static float number(String key, float fallback) {
		Float v = state.numbers().get(key);
		return v != null ? v : fallback;
	}

	/** The pack's #defines; they go before the built-in defaults, which only fill in what is missing. */
	static String defines(State s) {
		StringBuilder sb = new StringBuilder("\n// ---- RTCraft shader pack: ").append(s.builtIn() ? "built-in" : s.name()).append('\n');
		s.defines().forEach((k, v) -> sb.append("#define ").append(k).append(' ').append(v).append('\n'));
		for (String hook : HOOKS) {
			if (!hook.equals("common") && s.hooks().containsKey(hook)) {
				sb.append("#define RT_HAS_").append(hook.toUpperCase(java.util.Locale.ROOT)).append('\n');
			}
		}
		return sb.toString();
	}

	/** The pack's GLSL files; they go after all #defines and before the built-in hook functions. */
	static String hooks(State s) {
		StringBuilder sb = new StringBuilder();
		for (String hook : HOOKS) {
			String code = s.hooks().get(hook);
			if (code == null) continue;
			sb.append("#line 1\n").append(code).append("\n");
		}
		return sb.toString();
	}

	/** Called when the active pack failed to compile: falls back to the built-in look until the next reload. */
	static void reject(String error) {
		String name = state.name();
		rejected = error;
		state = State.BUILT_IN;
		RTCraftClient.LOG.error("RTCraft shader pack {} failed to compile, using the built-in look:\n{}", name, error);
		net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
		mc.execute(() -> {
			if (mc.gui != null) {
				String first = error.lines().filter(l -> l.contains("error")).findFirst().orElse(error.lines().findFirst().orElse(""));
				mc.gui.hud.getChat().addClientSystemMessage(Component.translatable("rtcraft.shaderpack.failed", name, first));
			}
		});
	}

	private RtShaderPack() {}
}
