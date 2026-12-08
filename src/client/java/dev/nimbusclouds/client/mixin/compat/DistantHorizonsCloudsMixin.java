package dev.nimbusclouds.client.mixin.compat;

import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Distant Horizons turns the player's "Clouds" option off once per session so vanilla clouds do not
 * draw over its distant terrain. Nimbus is only called while that option is on, so keep it on while
 * Nimbus is drawing. The target is internal to DH: if it is renamed, this simply does not apply.
 */
@Pseudo
@Mixin(targets = "com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftClientWrapper", remap = false)
abstract class DistantHorizonsCloudsMixin {
	@Inject(method = "disableVanillaClouds", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
	private void nimbusclouds$keepClouds(CallbackInfo ci) {
		if (NimbusCloudRenderer.enabled()) {
			ci.cancel();
		}
	}
}
