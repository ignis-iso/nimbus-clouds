package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Rain only below the clouds, in clear weather only under rain clouds, of varying strength, and rain or
 * snow by the climate on the ground. See {@link LocalWeather}.
 */
@Mixin(WeatherEffectRenderer.class)
abstract class WeatherEffectRendererMixin {
	@Redirect(
		method = "extractRenderState",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F")
	)
	private float nimbusclouds$localRainLevel(ClientLevel level, float partialTicks) {
		return LocalWeather.effectLevel(level, partialTicks);
	}

	@Redirect(
		method = "extractRenderState",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/multiplayer/ClientLevel;getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;"
		)
	)
	private Biome.Precipitation nimbusclouds$groundPrecipitation(ClientLevel level, BlockPos pos) {
		return LocalWeather.precipitationAt(level, pos);
	}

	@Inject(method = "extractRenderState", at = @At("TAIL"))
	private void nimbusclouds$rainUnderClouds(ClientLevel level, float partialTicks, Vec3 cameraPos, WeatherRenderState renderState, CallbackInfo ci) {
		LocalWeather.filter(level, renderState.rainColumns, false);
		LocalWeather.filter(level, renderState.snowColumns, true);
	}
}
