package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.WeatherAttributes;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Above the clouds the sky, the light and the clouds' own colour are those of a clear day, whatever
 * the weather below. Client levels only: the server's weather (and the integrated server's) is untouched.
 */
@Mixin(EnvironmentAttributeSystem.class)
abstract class EnvironmentAttributeSystemMixin {
	@Redirect(
		method = "addDynamicLayers",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/attribute/WeatherAttributes$WeatherAccess;from(Lnet/minecraft/world/level/Level;)Lnet/minecraft/world/attribute/WeatherAttributes$WeatherAccess;"
		)
	)
	private static WeatherAttributes.WeatherAccess nimbusclouds$clearAboveClouds(Level level) {
		WeatherAttributes.WeatherAccess vanilla = WeatherAttributes.WeatherAccess.from(level);
		if (!level.isClientSide()) {
			return vanilla;
		}

		return new WeatherAttributes.WeatherAccess() {
			@Override
			public float rainLevel() {
				return vanilla.rainLevel() * LocalWeather.skyWeather();
			}

			@Override
			public float thunderLevel() {
				return vanilla.thunderLevel() * LocalWeather.skyWeather();
			}
		};
	}
}
