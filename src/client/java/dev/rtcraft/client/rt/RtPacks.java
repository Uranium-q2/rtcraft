package dev.rtcraft.client.rt;

import dev.rtcraft.client.RTCraftClient;
import net.fabricmc.fabric.api.resource.v1.ResourceLoader;
import net.fabricmc.fabric.api.resource.v1.pack.PackActivationType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.repository.PackRepository;

/**
 * Built-in resource packs shipped inside the mod jar (src/client/resources/resourcepacks):
 * <ul>
 * <li>{@code smooth_font}: anti-aliased TrueType text (Fira Sans) instead of the square pixel font;</li>
 * <li>{@code clear_water}: a flat, more transparent water texture, so the RT water shader has no stripes to hide
 * and can remove the known tint exactly;</li>
 * <li>{@code clear_glass}: glass with a thin edge and without the pixel streaks, which read as dots on the view.</li>
 * </ul>
 * All are on by default and can be switched in the RTCraft video settings or the Resource Packs screen.
 */
public final class RtPacks {
	public static final String SMOOTH_FONT = "rtcraft:smooth_font";
	/** Text font choices: OFF keeps the vanilla pixel font; each other entry is one built-in font pack. */
	public enum Font {
		OFF(null, "off"),
		FIRA_SANS("smooth_font", "fira"),
		VARELA_ROUND("smooth_font_round", "round"),
		LATO("smooth_font_lato", "lato");

		public final String pack;
		public final String key;

		Font(String pack, String key) {
			this.pack = pack;
			this.key = key;
		}

		public String id() {
			return this.pack == null ? null : "rtcraft:" + this.pack;
		}
	}
	public static final String CLEAR_WATER = "rtcraft:clear_water";
	public static final String CLEAR_GLASS = "rtcraft:clear_glass";

	public static void register() {
		ModContainer mod = FabricLoader.getInstance().getModContainer("rtcraft").orElseThrow();
		for (Font f : Font.values()) {
			if (f.pack == null) continue;
			ResourceLoader.registerBuiltinPack(Identifier.fromNamespaceAndPath("rtcraft", f.pack), "resourcepacks/" + f.pack, mod,
				Component.translatable("pack.rtcraft." + f.pack),
				f == Font.FIRA_SANS ? PackActivationType.DEFAULT_ENABLED : PackActivationType.NORMAL);
		}
		ResourceLoader.registerBuiltinPack(Identifier.fromNamespaceAndPath("rtcraft", "clear_water"), "resourcepacks/clear_water", mod,
			Component.translatable("pack.rtcraft.clear_water"), PackActivationType.DEFAULT_ENABLED);
		ResourceLoader.registerBuiltinPack(Identifier.fromNamespaceAndPath("rtcraft", "clear_glass"), "resourcepacks/clear_glass", mod,
			Component.translatable("pack.rtcraft.clear_glass"), PackActivationType.DEFAULT_ENABLED);
		// a sample RTCraft shader pack: off by default, also a template for making your own (docs/shaderpacks.md)
		ResourceLoader.registerBuiltinPack(Identifier.fromNamespaceAndPath("rtcraft", "shader_warm_film"), "resourcepacks/shader_warm_film", mod,
			Component.translatable("pack.rtcraft.shader_warm_film"), PackActivationType.NORMAL);
	}

	public static boolean isEnabled(String id) {
		Minecraft mc = Minecraft.getInstance();
		return mc != null && mc.getResourcePackRepository().getSelectedIds().contains(id);
	}

	/** The font pack currently selected (the first one if several are on). */
	public static Font font() {
		for (Font f : Font.values()) if (f.pack != null && isEnabled(f.id())) return f;
		return Font.OFF;
	}

	/** Selects one font pack (or none) and reloads the resources once. */
	public static void setFont(Font choice) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		PackRepository repo = mc.getResourcePackRepository();
		boolean changed = false;
		for (Font f : Font.values()) {
			if (f.pack == null || !repo.isAvailable(f.id())) continue;
			changed |= f == choice ? repo.addPack(f.id()) : repo.removePack(f.id());
		}
		if (changed) mc.options.updateResourcePacks(repo);
	}

	/** Turns a pack on or off and reloads the resources if anything changed. */
	public static void setEnabled(String id, boolean on) {
		setEnabled(java.util.List.of(id), on);
	}

	/** The same for several packs, with one reload. */
	public static void setEnabled(java.util.List<String> ids, boolean on) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) return;
		PackRepository repo = mc.getResourcePackRepository();
		boolean changed = false;
		for (String id : ids) {
			if (!repo.isAvailable(id)) {
				RTCraftClient.LOG.warn("RTCraft pack {} is not available", id);
				continue;
			}
			changed |= on ? repo.addPack(id) : repo.removePack(id);
		}
		if (changed) mc.options.updateResourcePacks(repo);
	}

	private RtPacks() {}
}
