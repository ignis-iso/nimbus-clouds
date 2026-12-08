package dev.nimbusclouds.client.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands vanilla's cloud rendering over to {@link NimbusCloudRenderer}. Vanilla still decides
 * when clouds are drawn (cloud option, dimension, OIT or classic transparency); only what is
 * drawn changes. When the mod is switched off, vanilla clouds come back untouched.
 */
@Mixin(CloudRenderer.class)
public abstract class CloudRendererMixin {
	@Inject(method = "prepare(ILnet/minecraft/client/CloudStatus;FILnet/minecraft/world/phys/Vec3;JF)V", at = @At("HEAD"), cancellable = true)
	private void nimbusclouds$prepare(
		int color, CloudStatus cloudStatus, float bottomY, int range, Vec3 cameraPosition, long gameTime, float partialTicks, CallbackInfo ci
	) {
		if (NimbusCloudRenderer.active()) {
			NimbusCloudRenderer.INSTANCE.prepare(color, cloudStatus, bottomY, range, cameraPosition, gameTime, partialTicks);
			ci.cancel();
		}
	}

	@Inject(method = "render(Lnet/minecraft/client/CloudStatus;Lcom/mojang/renderpearl/api/commands/RenderPass;)V", at = @At("HEAD"), cancellable = true)
	private void nimbusclouds$render(CloudStatus cloudStatus, RenderPass renderPass, CallbackInfo ci) {
		if (NimbusCloudRenderer.active()) {
			// With a shader pack the clouds are drawn later, over the pack's frame.
			if (!NimbusCloudRenderer.overShaderPack()) {
				NimbusCloudRenderer.INSTANCE.render(renderPass);
			}

			ci.cancel();
		}
	}

	@Inject(method = "renderOit", at = @At("HEAD"), cancellable = true)
	private void nimbusclouds$renderOit(
		CloudStatus cloudStatus, OitStage stage, GpuTextureView mainDepthTextureView, OitRenderPassProvider.Parameters params, CallbackInfo ci
	) {
		if (NimbusCloudRenderer.active()) {
			if (!NimbusCloudRenderer.overShaderPack()) {
				NimbusCloudRenderer.INSTANCE.renderOit(stage, mainDepthTextureView, params);
			}

			ci.cancel();
		}
	}

	@Inject(method = "endFrame", at = @At("HEAD"))
	private void nimbusclouds$endFrame(CallbackInfo ci) {
		NimbusCloudRenderer.INSTANCE.endFrame();
	}

	@Inject(method = "markForRebuild", at = @At("HEAD"))
	private void nimbusclouds$markForRebuild(CallbackInfo ci) {
		NimbusCloudRenderer.INSTANCE.markForRebuild();
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void nimbusclouds$close(CallbackInfo ci) {
		NimbusCloudRenderer.INSTANCE.close();
	}
}
