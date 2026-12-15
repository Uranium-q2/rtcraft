package dev.rtcraft.testmod;

import net.fabricmc.api.ModInitializer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;

/** Blocks as another mod would add them; only in the capture run, never in the released jar. */
public final class TestBlocks implements ModInitializer {
	@Override
	public void onInitialize() {
		add("violet_lamp", BlockBehaviour.Properties.of().lightLevel(s -> 15));
		add("teal_glass", BlockBehaviour.Properties.of().noOcclusion());
		add("table", BlockBehaviour.Properties.of().noOcclusion());
		add("lattice", BlockBehaviour.Properties.of().noOcclusion());
	}

	private static void add(String name, BlockBehaviour.Properties properties) {
		ResourceKey<Block> key = ResourceKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath("rtcraft_testmod", name));
		Registry.register(BuiltInRegistries.BLOCK, key, new Block(properties.setId(key)));
	}
}
