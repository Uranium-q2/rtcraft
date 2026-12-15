package dev.rtcraft.client.rt;

import com.mojang.blaze3d.platform.NativeImage;
import dev.rtcraft.client.RTCraftClient;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.reloader.SimpleReloadListener;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.PreparableReloadListener;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * LabPBR materials from resource packs: for every block texture that comes with a {@code _n.png} (normal map: RG normal,
 * B ambient occlusion, A height) and/or {@code _s.png} (specular: R smoothness, G F0 / metal, B porosity / SSS,
 * A emission) both maps are resampled to one size and stacked into two texture arrays, one layer per texture.
 * WorldAccel tags every face of the RT geometry with its layer, the resolve shader reads the maps from there.
 */
public final class PbrMaterials {
	public static final int MAX_LAYERS = 2048;
	private static final int MAX_RES = Math.max(16, Integer.getInteger("rtcraft.pbrRes", 128));
	private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rtcraft.pbr", "true"));

	/** Loaded maps: layer pixels as RGBA bytes (r | g << 8 | b << 16 | a << 24), res x res per layer. */
	public record Set(Map<Identifier, Integer> layers, int res, int[] normal, int[] specular) {
		public int count() {
			return this.layers.size();
		}
	}

	private static final Set EMPTY = new Set(Map.of(), 1, new int[0], new int[0]);
	private static volatile Set current = EMPTY;
	private static volatile int generation;

	private PbrMaterials() {}

	public static void register() {
		ResourceLoader.get(PackType.CLIENT_RESOURCES).registerReloadListener(
			Identifier.fromNamespaceAndPath("rtcraft", "pbr_materials"),
			new SimpleReloadListener<Set>() {
				@Override
				protected Set prepare(PreparableReloadListener.SharedState shared) {
					return ENABLED ? load(shared.resourceManager()) : EMPTY;
				}

				@Override
				protected void apply(Set loaded, PreparableReloadListener.SharedState shared) {
					if (loaded.count() == 0 && current.count() == 0) return;
					current = loaded;
					generation++;
					RTCraftClient.LOG.info("RTCraft PBR: {} block textures with LabPBR maps ({}x{})", loaded.count(), loaded.res(), loaded.res());
				}
			});
	}

	public static Set current() {
		return current;
	}

	/** Drops the CPU copy of the maps once they are on the GPU (layer lookup stays). */
	public static void releasePixels() {
		Set s = current;
		if (s.normal() != null) current = new Set(s.layers(), s.res(), null, null);
	}

	public static int generation() {
		return generation;
	}

	/** Layer + 1 of the sprite's maps, or 0 when the resource packs have none for it. */
	public static int layerOf(TextureAtlasSprite sprite) {
		Set s = current;
		if (s.count() == 0) return 0;
		Integer l = s.layers.get(sprite.contents().name());
		return l == null ? 0 : l + 1;
	}

	private static Set load(ResourceManager rm) {
		// texture name (minecraft:block/stone) -> [normal, specular] resources
		Map<Identifier, Resource[]> found = new TreeMap<>();
		Map<Identifier, Resource> res = rm.listResources("textures/block", id -> id.getPath().endsWith("_n.png") || id.getPath().endsWith("_s.png"));
		for (Map.Entry<Identifier, Resource> e : res.entrySet()) {
			String path = e.getKey().getPath();
			boolean normal = path.endsWith("_n.png");
			String base = path.substring("textures/".length(), path.length() - "_n.png".length());
			Identifier name = Identifier.fromNamespaceAndPath(e.getKey().getNamespace(), base);
			found.computeIfAbsent(name, k -> new Resource[2])[normal ? 0 : 1] = e.getValue();
		}
		if (found.isEmpty()) return EMPTY;

		// read everything first: the array size is the largest texture (capped), smaller ones are scaled up
		Map<Identifier, NativeImage[]> images = new HashMap<>();
		int size = 16;
		try {
			for (Map.Entry<Identifier, Resource[]> e : found.entrySet()) {
				if (images.size() >= MAX_LAYERS) break;
				NativeImage[] pair = new NativeImage[2];
				for (int i = 0; i < 2; i++) {
					Resource r = e.getValue()[i];
					if (r == null) continue;
					try (InputStream in = r.open()) {
						pair[i] = NativeImage.read(in);
						size = Math.max(size, pair[i].getWidth());
					} catch (Exception ex) {
						RTCraftClient.LOG.debug("RTCraft PBR: cannot read {}: {}", e.getKey(), ex.toString());
					}
				}
				if (pair[0] != null || pair[1] != null) images.put(e.getKey(), pair);
			}
			int resPx = Math.min(Integer.highestOneBit(size) < size ? Integer.highestOneBit(size) * 2 : size, MAX_RES);
			Map<Identifier, Integer> layers = new HashMap<>();
			int[] normal = new int[images.size() * resPx * resPx];
			int[] specular = new int[images.size() * resPx * resPx];
			int layer = 0;
			for (Map.Entry<Identifier, NativeImage[]> e : new TreeMap<>(images).entrySet()) {
				NativeImage[] pair = e.getValue();
				int o = layer * resPx * resPx;
				resample(pair[0], normal, o, resPx, 0xFFFF8080); // flat normal, no AO, full height
				resample(pair[1], specular, o, resPx, 0xFF000000); // rough dielectric, no emission
				layers.put(e.getKey(), layer++);
			}
			return new Set(layers, resPx, normal, specular);
		} finally {
			for (NativeImage[] pair : images.values()) {
				for (NativeImage im : pair) if (im != null) im.close();
			}
		}
	}

	/** Nearest-neighbour resample of the first (square) animation frame into out[o..], as ABGR (= RGBA bytes). */
	private static void resample(NativeImage im, int[] out, int o, int res, int fallback) {
		if (im == null) {
			java.util.Arrays.fill(out, o, o + res * res, fallback);
			return;
		}
		int w = im.getWidth();
		int h = Math.min(im.getHeight(), w); // animated strips: frame 0
		for (int y = 0; y < res; y++) {
			int sy = y * h / res;
			for (int x = 0; x < res; x++) {
				int argb = im.getPixel(x * w / res, sy);
				out[o + y * res + x] = (argb >> 16 & 255) | (argb >> 8 & 255) << 8 | (argb & 255) << 16 | (argb >>> 24) << 24;
			}
		}
	}
}
