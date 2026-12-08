package dev.nimbusclouds.client.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * With a shader pack, Iris drops our draws inside the world passes. Here the pack has finished the
 * frame (its final pass already ran) but the world's depth is still there and the projection is
 * still the world's: Nimbus draws its clouds on top, hidden behind terrain by that depth.
 */
@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
	@Shadow
	@Final
	private RenderTarget mainRenderTarget;

	@Shadow
	@Final
	private GameRenderState gameRenderState;

	@Inject(method = "render3dHud", at = @At("HEAD"))
	private void nimbusclouds$cloudsOverShaderPack(CallbackInfo ci) {
		NimbusCloudRenderer.renderOverShaderPack(this.gameRenderState.levelRenderState, this.mainRenderTarget);
	}
}
