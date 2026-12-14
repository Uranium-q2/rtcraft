package dev.rtcraft.client.mixin;

import dev.rtcraft.client.rt.RtConfig;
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
		this.list.addHeader(Component.translatable("options.rtcraft.header").withStyle(ChatFormatting.BOLD, ChatFormatting.UNDERLINE));
		this.list.addSmall(enabled, water, cinematic, customSky);
		this.list.addBig(renderScale);
	}
}
