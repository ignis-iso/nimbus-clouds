package dev.nimbusclouds.client.mixin;

import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The rain and thunder levels, with their previous tick's values, set without clamping both at once. */
@Mixin(Level.class)
public interface LevelAccessor {
	@Accessor("rainLevel")
	float nimbusclouds$getRainLevel();

	@Accessor("rainLevel")
	void nimbusclouds$setRainLevel(float value);

	@Accessor("oRainLevel")
	void nimbusclouds$setORainLevel(float value);

	@Accessor("thunderLevel")
	float nimbusclouds$getThunderLevel();

	@Accessor("thunderLevel")
	void nimbusclouds$setThunderLevel(float value);

	@Accessor("oThunderLevel")
	void nimbusclouds$setOThunderLevel(float value);
}
