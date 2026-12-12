package dev.nimbusclouds.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.nimbusclouds.client.render.EmissiveRedraw;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The solid core of a beacon (or end gateway) beam glows: it is noted so that it can be painted again
 * over the cloud shadows (see EmissiveRedraw). The beam is drawn exactly as before. Not required: if
 * another mod reshapes this method, the beam just takes the shadow like everything else.
 */
@Mixin(BeaconRenderer.class)
abstract class BeaconRendererMixin {
	@WrapOperation(
		method = "submitBeaconBeam(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/resources/Identifier;FFIIIFF)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitCustomGeometry(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/rendertype/RenderType;Lnet/minecraft/client/renderer/SubmitNodeCollector$CustomGeometryRenderer;)V",
			ordinal = 0
		),
		require = 0
	)
	private static void nimbusclouds$noteGlowingCore(
		SubmitNodeCollector collector, PoseStack poseStack, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer geometry, Operation<Void> original
	) {
		original.call(collector, poseStack, renderType, geometry);
		EmissiveRedraw.record(poseStack.last().copy(), renderType, geometry);
	}
}
