package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import dev.nimbusclouds.client.weather.WeatherTransition;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.WeatherAttributes;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Above the clouds the sky, the light and the clouds' own colour are those of a clear day, whatever
 * the weather below. Below them, an overcast sky greys the sky and dims the light, like a lighter rain. Client levels only: the server's weather (and the integrated server's) is untouched.
 */
@Mixin(EnvironmentAttributeSystem.class)
abstract class EnvironmentAttributeSystemMixin {
	/** How much of rain's grey sky and dim light a full overcast brings. */
	private static final float OVERCAST_SKY = 0.65F;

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
				// An overcast sky (and the rain clouds coming in before the rain) greys the sky and dims the light too.
				return Math.max(vanilla.rainLevel(), OVERCAST_SKY * WeatherTransition.overcast(1.0F)) * LocalWeather.skyWeather();
			}

			@Override
			public float thunderLevel() {
				return vanilla.thunderLevel() * LocalWeather.skyWeather();
			}
		};
	}
}
