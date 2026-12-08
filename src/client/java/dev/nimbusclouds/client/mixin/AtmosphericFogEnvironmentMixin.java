package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** No grey rain haze above the clouds. See {@link LocalWeather#skyWeather()}. */
@Mixin(AtmosphericFogEnvironment.class)
abstract class AtmosphericFogEnvironmentMixin {
	@Redirect(
		method = {"getBaseColor", "updateRainFogState"},
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F")
	)
	private float nimbusclouds$skyRain(ClientLevel level, float partialTicks) {
		return LocalWeather.skyRainLevel(level, partialTicks);
	}

	@Redirect(
		method = "getBaseColor",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getThunderLevel(F)F")
	)
	private float nimbusclouds$skyThunder(ClientLevel level, float partialTicks) {
		return LocalWeather.skyThunderLevel(level, partialTicks);
	}
}
