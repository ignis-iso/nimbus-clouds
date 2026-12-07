package dev.nimbusclouds.client.mixin;

import net.minecraft.world.level.biome.BiomeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * The client only knows a hashed form of the world seed (used for biome blending). It is the
 * same for every player on a server, so it makes a good shared seed for the clouds.
 */
@Mixin(BiomeManager.class)
public interface BiomeManagerAccessor {
	@Accessor("biomeZoomSeed")
	long nimbusclouds$getBiomeZoomSeed();
}
