package dev.rtcraft.client.mixin;

import com.mojang.serialization.Codec;
import dev.rtcraft.client.rt.Dlss;
import dev.rtcraft.client.rt.RtConfig;
import dev.rtcraft.client.rt.RtPacks;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds an "RTCraft" section with on/off switches at the bottom of Options → Video Settings. */
@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
	private VideoSettingsScreenMixin(Screen lastScreen, Options options, Component title) {
		super(lastScreen, options, title);
	}

	@Inject(method = "addOptions", at = @At("TAIL"))
	private void rtcraft$addOptions(CallbackInfo ci) {
		if (this.list == null) return;
		OptionInstance<Boolean> enabled = OptionInstance.createBoolean(
			"options.rtcraft.enabled",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.enabled.tooltip")),
			RtConfig.enabled(),
			v -> RtConfig.setEnabled(v));
		OptionInstance<Boolean> water = OptionInstance.createBoolean(
			"options.rtcraft.water",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.water.tooltip")),
			RtConfig.water(),
			v -> RtConfig.setWater(v));
		OptionInstance<Boolean> cinematic = OptionInstance.createBoolean(
			"options.rtcraft.cinematic",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.cinematic.tooltip")),
			RtConfig.cinematic(),
			v -> RtConfig.setCinematic(v));
		OptionInstance<Boolean> customSky = OptionInstance.createBoolean(
			"options.rtcraft.sky",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.sky.tooltip")),
			RtConfig.customSky(),
			v -> RtConfig.setCustomSky(v));
		OptionInstance<Integer> renderScale = new OptionInstance<>(
			"options.rtcraft.renderScale",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.renderScale.tooltip")),
			(caption, value) -> Options.genericValueLabel(caption, Component.literal(value + "%")),
			new OptionInstance.IntRange(33, 100, false),
			RtConfig.renderScale(),
			v -> RtConfig.setRenderScale(v));
		OptionInstance<RtPacks.Font> smoothFont = new OptionInstance<>(
			"options.rtcraft.smoothFont",
			OptionInstance.cachedConstantTooltip(Component.translatable("options.rtcraft.smoothFont.tooltip")),
			(caption, value) -> Component.translatable("options.rtcraft.font." + value.key),
			new OptionInstance.Enum<>(List.of(RtPacks.Font.values()),
				Codec.STRING.xmap(k -> { for (RtPacks.Font f : RtPacks.Font.values()) if (f.key.equals(k)) return f; return RtPacks.Font.OFF; }, f -> f.key)),
			RtPacks.font(),
			RtPacks::setFont);
		boolean dlssReady = Dlss.ready();
		OptionInstance<Dlss.Mode> dlss = new OptionInstance<>(
			"options.rtcraft.dlss",
			OptionInstance.cachedConstantTooltip(dlssReady
				? Component.translatable("options.rtcraft.dlss.tooltip")
				: Component.translatable("options.rtcraft.dlss.unavailable", Dlss.status())),
			(caption, value) -> Component.translatable("options.rtcraft.dlss." + value.key),
			new OptionInstance.Enum<>(dlssReady ? List.of(Dlss.Mode.values()) : List.of(Dlss.Mode.OFF),
				Codec.STRING.xmap(Dlss.Mode::byKey, m -> m.key)),
			dlssReady ? RtConfig.dlssMode() : Dlss.Mode.OFF,
			v -> RtConfig.setDlssMode(v));
		this.list.addHeader(Component.translatable("options.rtcraft.header").withStyle(ChatFormatting.BOLD, ChatFormatting.UNDERLINE));
		this.list.addSmall(enabled, water, cinematic, customSky);
		this.list.addSmall(dlss, renderScale);
		this.list.addSmall(smoothFont, null);
	}
}
