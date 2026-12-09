package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import org.jspecify.annotations.Nullable;

/**
 * The sky of a shader pack, read from its finished frame before the clouds go over it. Each pack
 * paints its own sky (warm glows at sunset, pink dawns, its own night), which the game's colours know
 * nothing about. Two tiny passes: the first averages the sky pixels (where the depth is still the
 * cleared one) of each part of a 16 x 9 grid over the screen, the second fills the parts hidden by
 * terrain from the sky around them and adds a summary row (the whole sky, its upper and its lower
 * half). The clouds read it in their vertex shader: the shaded parts take the hue of the pack's sky,
 * the light at sunset takes its glow, and the distance fades them into the sky right behind them.
 */
final class SkyProbe implements AutoCloseable {
	static final int COLUMNS = 16;
	static final int ROWS = 9;

	private @Nullable GpuTexture raw;
	private @Nullable GpuTextureView rawView;
	private @Nullable GpuTexture filled;
	private @Nullable GpuTextureView filledView;

	/** Reads the frame in {@code main} (colour and depth); returns the probe, {@code ROWS + 1} rows high. */
	GpuTextureView update(RenderTarget main) {
		if (this.filledView == null) {
			int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
			var device = RenderSystem.getDevice();
			this.raw = device.createTexture(() -> "Nimbus sky probe", usage, GpuFormat.RGBA16_FLOAT, COLUMNS, ROWS + 1, 1, 1);
			this.rawView = device.createTextureView(this.raw);
			this.filled = device.createTexture(() -> "Nimbus sky probe (filled)", usage, GpuFormat.RGBA16_FLOAT, COLUMNS, ROWS + 1, 1, 1);
			this.filledView = device.createTextureView(this.filled);
		}

		var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
		var encoder = RenderSystem.getDevice().createCommandEncoder();
		try (RenderPass pass = encoder.createRenderPass(RenderPassDescriptor.builder(() -> "Nimbus sky probe").withColorAttachment(this.rawView).build())) {
			pass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.SKY_PROBE));
			pass.setUniform("ProbeColor", main.getColorTextureView(), nearest);
			pass.setUniform("ProbeDepth", main.getDepthTextureView(), nearest);
			pass.draw(3, 1, 0, 0);
		}

		try (RenderPass pass = encoder.createRenderPass(RenderPassDescriptor.builder(() -> "Nimbus sky probe fill").withColorAttachment(this.filledView).build())) {
			pass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.SKY_PROBE_FILL));
			pass.setUniform("ProbeRaw", this.rawView, nearest);
			pass.draw(3, 1, 0, 0);
		}

		return this.filledView;
	}

	@Override
	public void close() {
		if (this.rawView != null) {
			this.rawView.close();
			this.raw.close();
			this.filledView.close();
			this.filled.close();
			this.rawView = null;
			this.raw = null;
			this.filledView = null;
			this.filled = null;
		}
	}
}
