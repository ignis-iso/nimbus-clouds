package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.render.VolumetricFog;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws the volumetric fog once the world's main pass has everything in it (terrain, water, clouds,
 * rain, with either kind of transparency) and before entity outlines, see-through features and the
 * hand. {@code executeOutline} runs at exactly that point of the main pass, outside any render pass.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererFogMixin {
	@Inject(method = "executeOutline", at = @At("HEAD"))
	private void nimbusclouds$volumetricFog(CallbackInfo ci) {
		VolumetricFog.INSTANCE.render();
	}
}
