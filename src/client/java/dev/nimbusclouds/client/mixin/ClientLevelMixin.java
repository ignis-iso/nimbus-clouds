package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Rain splashes and rain sounds follow the same local weather as the falling rain. */
@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
	@Redirect(
		method = "tickWeatherEffects",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F")
	)
	private float nimbusclouds$localRainLevel(ClientLevel level, float partialTicks) {
		return LocalWeather.splashLevel(level, partialTicks);
	}

	@Redirect(
		method = "tickWeatherEffects",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/multiplayer/ClientLevel;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"
		)
	)
	private Biome.Precipitation nimbusclouds$localPrecipitation(ClientLevel level, BlockPos pos) {
		Biome.Precipitation precipitation = level.getPrecipitationAt(pos);
		return precipitation == Biome.Precipitation.NONE || LocalWeather.rainsAt(level, pos) ? precipitation : Biome.Precipitation.NONE;
	}
}
