package dev.rtcraft.dlss.mixin;

import com.mojang.serialization.Codec;
import dev.rtcraft.dlss.Dlss;
import dev.rtcraft.dlss.DlssConfig;
import java.util.List;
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

/** Adds a DLSS button at the bottom of Options → Video Settings. */
@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
	private VideoSettingsScreenMixin(Screen lastScreen, Options options, Component title) {
		super(lastScreen, options, title);
	}

	@Inject(method = "addOptions", at = @At("TAIL"))
	private void rtcraftDlss$addOptions(CallbackInfo ci) {
		if (this.list == null) return;
		boolean ready = Dlss.ready();
		OptionInstance<Dlss.Mode> dlss = new OptionInstance<>(
			"options.rtcraft_dlss.dlss",
			OptionInstance.cachedConstantTooltip(ready
				? Component.translatable("options.rtcraft_dlss.dlss.tooltip")
				: Component.translatable("options.rtcraft_dlss.dlss.unavailable", Dlss.status())),
			(caption, value) -> Component.translatable("options.rtcraft_dlss.dlss." + value.key),
			new OptionInstance.Enum<>(ready ? List.of(Dlss.Mode.values()) : List.of(Dlss.Mode.OFF),
				Codec.STRING.xmap(Dlss.Mode::byKey, m -> m.key)),
			ready ? DlssConfig.mode() : Dlss.Mode.OFF,
			DlssConfig::setMode);
		this.list.addSmall(dlss, null);
	}
}
