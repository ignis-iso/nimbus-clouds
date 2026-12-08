package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The sun, the moon and the stars shine above the clouds while it rains below. */
@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {
	@Redirect(
		method = "extractRenderState",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F")
	)
	private float nimbusclouds$skyRain(ClientLevel level, float partialTicks) {
		return LocalWeather.skyRainLevel(level, partialTicks);
	}
}
