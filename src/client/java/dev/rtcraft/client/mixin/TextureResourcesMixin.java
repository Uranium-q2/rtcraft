package dev.rtcraft.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.texture.TextureResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Lets RTCraft copy entity textures and skins on the GPU, for mobs seen in reflections. */
@Mixin(TextureResources.class)
abstract class TextureResourcesMixin {
	@ModifyExpressionValue(method = "from2dImage*", at = @At(value = "CONSTANT", args = "intValue=5"), require = 0)
	private static int rtcraft$copySource(int usage) {
		return usage | GpuTexture.USAGE_COPY_SRC;
	}
}
