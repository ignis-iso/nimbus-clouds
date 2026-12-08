package dev.nimbusclouds.client.mixin;

import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Dims the sky light while clouds cover the sun or moon. Only the picture changes: light levels stay. */
@Mixin(LightmapRenderStateExtractor.class)
abstract class LightmapRenderStateExtractorMixin {
	@Inject(method = "extract", at = @At("TAIL"))
	private void nimbusclouds$shadeSkyLight(LightmapRenderState renderState, float partialTicks, CallbackInfo ci) {
		if (renderState.needsUpdate) {
			renderState.skyFactor *= NimbusCloudRenderer.skyLightFactor();
		}
	}
}
