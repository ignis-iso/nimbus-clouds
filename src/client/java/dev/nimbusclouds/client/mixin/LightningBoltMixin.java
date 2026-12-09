package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.weather.Lightning;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The thunder of the game's lightning bolts arrives after the time sound takes to get here, and the
 * cloud above the bolt lights up (see {@link Lightning#vanillaBolt}). Only the client's bolts: on
 * the server this call is never reached.
 */
@Mixin(LightningBolt.class)
abstract class LightningBoltMixin {
	@Redirect(
		method = "tick",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/Level;playLocalSound(DDDLnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FFZ)V",
			ordinal = 0
		)
	)
	private void nimbusclouds$delayedThunder(
		Level level, double x, double y, double z, SoundEvent sound, SoundSource source, float volume, float pitch, boolean distanceDelay
	) {
		if (level instanceof ClientLevel client) {
			Lightning.vanillaBolt(client, x, y, z, sound, source, volume, pitch, distanceDelay);
		} else {
			level.playLocalSound(x, y, z, sound, source, volume, pitch, distanceDelay);
		}
	}
}
