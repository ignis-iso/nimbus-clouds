package dev.nimbusclouds.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import net.minecraft.client.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla's far plane stops at the vanilla cloud range (2048 blocks at most). Distant and upper
 * clouds reach further: past the plane they are cut, and near it depth precision is so poor that
 * faces fight and flicker. Push the plane out to where the clouds end.
 */
@Mixin(Camera.class)
abstract class CameraMixin {
	@ModifyExpressionValue(method = "update", at = @At(value = "INVOKE", target = "Ljava/lang/Math;max(FF)F", ordinal = 0))
	private float nimbusclouds$fitClouds(float depthFar) {
		return Math.max(depthFar, NimbusCloudRenderer.cloudReach());
	}
}
