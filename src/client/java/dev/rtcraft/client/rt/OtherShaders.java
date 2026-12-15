package dev.rtcraft.client.rt;

import dev.rtcraft.client.RTCraftClient;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;

/**
 * Steps aside for another shader mod: while an Iris shader pack is in use, everything RTCraft changes in the picture is
 * off (ray traced passes, sky, water, fog, DLSS, render scale, the clear water and glass textures). It all comes back
 * when the shader pack is turned off. The player's RTCraft settings are not touched.
 */
public final class OtherShaders {
	private static final Method IN_USE;
	private static final Object API;

	static {
		Method m = null;
		Object api = null;
		try {
			Class<?> c = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
			api = c.getMethod("getInstance").invoke(null);
			m = c.getMethod("isShaderPackInUse");
		} catch (Throwable ignored) {
			// Iris not installed
		}
		IN_USE = m;
		API = api;
	}

	/** The texture packs made for RTCraft's own water and glass. */
	private static final List<String> LOOK_PACKS = List.of(RtPacks.CLEAR_WATER, RtPacks.CLEAR_GLASS);
	/** Iris can report "no pack" for a moment while it reloads: the texture packs wait this many ticks. */
	private static final int SETTLE_TICKS = 20;

	private static boolean last;
	private static int stable;

	/** Whether another mod's shader pack is drawing the level now. */
	public static boolean active() {
		if (IN_USE == null) return false;
		try {
			return (boolean) IN_USE.invoke(API);
		} catch (Throwable t) {
			return false;
		}
	}

	/** Every client tick: takes the look packs out while another shader pack is on, and puts them back afterwards. */
	public static void tick(Minecraft mc) {
		boolean now = active();
		if (now != last) {
			last = now;
			stable = 0;
			RTCraftClient.LOG.info(now ? "Another shader pack is on: RTCraft's graphics are paused" : "The other shader pack is off: RTCraft's graphics are back");
		}
		if (stable > SETTLE_TICKS || ++stable <= SETTLE_TICKS) return;
		List<String> suspended = RtConfig.suspendedPacks();
		if (now) {
			List<String> on = LOOK_PACKS.stream().filter(RtPacks::isEnabled).toList();
			if (on.isEmpty()) return;
			List<String> all = new ArrayList<>(suspended);
			for (String id : on) if (!all.contains(id)) all.add(id);
			RtConfig.setSuspendedPacks(all);
			RtPacks.setEnabled(on, false);
		} else if (!suspended.isEmpty()) {
			RtConfig.setSuspendedPacks(List.of());
			RtPacks.setEnabled(suspended, true);
		}
	}

	private OtherShaders() {}
}
