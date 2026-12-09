package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.WeatherTransition;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The server's rain and thunder levels go to {@link WeatherTransition}, which sets the level's at its own pace. */
@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
	@Redirect(
		method = "handleGameEvent",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;setRainLevel(F)V")
	)
	private void nimbusclouds$rainLevel(ClientLevel level, float value) {
		WeatherTransition.serverRain(level, value);
	}

	@Redirect(
		method = "handleGameEvent",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;setThunderLevel(F)V")
	)
	private void nimbusclouds$thunderLevel(ClientLevel level, float value) {
		WeatherTransition.serverThunder(level, value);
	}
}
