package dev.nimbusclouds.client.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import dev.nimbusclouds.client.render.SkyHorizon;
import dev.nimbusclouds.client.weather.LocalWeather;
import net.minecraft.client.Camera;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The sun, the moon and the stars shine above the clouds while it rains below; seen from high up,
 * the sky's horizon sinks to meet the far edge of the clouds.
 */
@Mixin(SkyRenderer.class)
abstract class SkyRendererMixin {
	@Redirect(
		method = "extractRenderState",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;getRainLevel(F)F")
	)
	private float nimbusclouds$skyRain(ClientLevel level, float partialTicks) {
		return LocalWeather.skyRainLevel(level, partialTicks);
	}

	@ModifyArg(
		method = "renderSkyDisc",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/renderpearl/api/commands/RenderPass;setVertexBuffer(ILcom/mojang/renderpearl/api/buffers/GpuBufferSlice;)V"
		),
		index = 1
	)
	private GpuBufferSlice nimbusclouds$skyDisc(GpuBufferSlice disc) {
		return SkyHorizon.disc(disc);
	}

	@Inject(method = "extractRenderState", at = @At("TAIL"))
	private void nimbusclouds$prepareSkyDisc(ClientLevel level, float partialTicks, Camera camera, SkyRenderState state, CallbackInfo ci) {
		boolean clouds = Minecraft.getInstance().options.cloudStatus().get() != CloudStatus.OFF;
		float dip = clouds ? NimbusCloudRenderer.skyDip() : 0.0F;
		SkyHorizon.prepare(dip);
		// The fog band below the horizon sinks by the same angle (only in the open air: under water
		// and below the world it is something else).
		if (dip >= 0.002F && state.hasSkyOccluder && state.occluderStartAngle == -1.0F) {
			float degrees = (float) Math.toDegrees(Math.atan(dip));
			state.occluderStartAngle -= degrees;
			state.occluderEndAngle -= degrees;
		}
	}
}
