package dev.nimbusclouds.client.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.nimbusclouds.client.render.EmissiveRedraw;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import dev.nimbusclouds.client.render.VolumetricFog;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Where the cloud shadows are drawn: right after the opaque world, before anything translucent.
 * With improved transparency the translucent world (water, clouds, rain) has its own pass after
 * the opaque one, so the shadows go just before it. With classic transparency it shares the opaque
 * world's pass, and the shadow pass (which reads the depth) cannot run in the middle of it: the
 * translucent part is held back and drawn in a pass of its own right after the shadows. Otherwise
 * the shadows would darken whatever translucent thing stands in front of shaded ground (clouds
 * fading in, rain curtains, the mist inside a cloud), since those leave the ground's depth behind.
 * Without shadows to draw this frame nothing is held back. Not required: if another mod reshapes
 * these methods, the game just has no cloud shadows (or draws them as before, at the end).
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererMixin {
	@Shadow
	@Final
	private LevelTargetBundle targets;

	/** The classic translucent world held back this frame, to be drawn after the shadows. */
	@Unique
	private @Nullable ChunkSectionsToRender nimbusclouds$heldSections;
	@Unique
	private FeatureRenderDispatcher.@Nullable PreparedFrame nimbusclouds$heldFeatures;
	@Unique
	private ChunkSectionsToRender.@Nullable ImprovedFogTextures nimbusclouds$heldFogTextures;
	@Unique
	private boolean nimbusclouds$heldWaterMask;
	@Unique
	private boolean nimbusclouds$replaying;

	@Shadow
	protected abstract void executeClassicTransparency(
		ChunkSectionsToRender chunkSectionsToRender, ChunkSectionsToRender.@Nullable ImprovedFogTextures improvedFogTextures,
		FeatureRenderDispatcher.PreparedFrame featureFrame, RenderPass renderPass, boolean hasWaterMask
	);

	@Inject(method = "executeOit", at = @At("HEAD"), require = 0)
	private void nimbusclouds$shadowsBeforeTranslucent(CallbackInfo ci) {
		NimbusCloudRenderer.renderShadows(this.targets.main.get());
	}

	@Inject(method = "executeClassicTransparency", at = @At("HEAD"), cancellable = true, require = 0)
	private void nimbusclouds$holdTranslucent(
		ChunkSectionsToRender chunkSectionsToRender, ChunkSectionsToRender.@Nullable ImprovedFogTextures improvedFogTextures,
		FeatureRenderDispatcher.PreparedFrame featureFrame, RenderPass renderPass, boolean hasWaterMask, CallbackInfo ci
	) {
		if (!this.nimbusclouds$replaying && NimbusCloudRenderer.shadowsPending()) {
			this.nimbusclouds$heldSections = chunkSectionsToRender;
			this.nimbusclouds$heldFeatures = featureFrame;
			this.nimbusclouds$heldFogTextures = improvedFogTextures;
			this.nimbusclouds$heldWaterMask = hasWaterMask;
			ci.cancel();
		}
	}

	/**
	 * The end of the world's main pass: the shadows (if they were not drawn before the translucent
	 * pass), the translucent world held back for them, then the volumetric fog, which must come after
	 * everything translucent. One handler, so that order never depends on how mixins are applied.
	 */
	@Inject(method = "executeOutline", at = @At("HEAD"), require = 0)
	private void nimbusclouds$afterWorld(CallbackInfo ci) {
		this.nimbusclouds$shadowsAfterWorld();
		EmissiveRedraw.clear();
		VolumetricFog.INSTANCE.render();
	}

	@Unique
	private void nimbusclouds$shadowsAfterWorld() {
		RenderTarget mainTarget = this.targets.main.get();
		NimbusCloudRenderer.renderShadows(mainTarget);
		ChunkSectionsToRender sections = this.nimbusclouds$heldSections;
		FeatureRenderDispatcher.PreparedFrame features = this.nimbusclouds$heldFeatures;
		this.nimbusclouds$heldSections = null;
		this.nimbusclouds$heldFeatures = null;
		if (sections == null || features == null) {
			return;
		}

		// The same attachments as the pass it was taken out of.
		try (RenderPass renderPass = RenderSystem.getDevice()
				.createCommandEncoder()
				.createRenderPass(() -> "Translucent (after cloud shadows)", RenderPassLayouts.COLOR_DEPTH, mainTarget.getColorTextureView(),
					Optional.empty(), mainTarget.getDepthTextureView(), OptionalDouble.empty())) {
			RenderSystem.bindDefaultUniforms(renderPass);
			renderPass.setUniform(
				"WaterMaskSampler", this.targets.waterMask.get().getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
			);
			this.nimbusclouds$replaying = true;
			this.executeClassicTransparency(sections, this.nimbusclouds$heldFogTextures, features, renderPass, this.nimbusclouds$heldWaterMask);
		} finally {
			this.nimbusclouds$replaying = false;
		}
	}
}
