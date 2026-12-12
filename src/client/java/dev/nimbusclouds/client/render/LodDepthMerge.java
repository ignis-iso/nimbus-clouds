package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.compat.IrisCompat;
import dev.nimbusclouds.client.compat.VoxyCompat;
import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPassLayouts;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL43C;
import org.slf4j.Logger;

/**
 * Voxy's and Distant Horizons' distant terrain written into the game's depth over a shader pack's
 * finished frame, before the clouds, their shadows and the fog are drawn over it. With a pack both draw
 * that terrain with a depth of their own, so the clouds took it for open sky and covered it. Voxy's
 * depth is a GL texture of Voxy's, copied (same format) into a texture of ours; DH's is a texture of
 * Iris's. A full-screen pass then moves every depth from that renderer's projection to the game's and
 * keeps the closer of the two. Any failure turns this off for the session.
 */
final class LodDepthMerge {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final int USAGE_UBO = 2 | 128;
	private static final int UBO_SIZE = 6 * 16;
	private static final int GL_TEXTURE_2D = 0x0DE1;

	static final LodDepthMerge INSTANCE = new LodDepthMerge();

	private @Nullable GpuTexture copy;
	private @Nullable GpuTextureView copyView;
	private @Nullable MappableRingBuffer voxyUbo;
	private @Nullable MappableRingBuffer dhUbo;
	private boolean broken;
	private final Set<String> announced = new HashSet<>();

	private LodDepthMerge() {
	}

	/** Writes Voxy's and Distant Horizons' terrain into the target's depth, where a shader pack drew any. */
	void merge(RenderTarget target) {
		GpuTextureView depth = target.getDepthTextureView();
		if (this.broken || depth == null) {
			return;
		}

		try {
			VoxyCompat.LodDepth voxy = VoxyCompat.irisDepth();
			if (voxy != null) {
				GpuTextureView source = this.copyOf(voxy);
				if (source != null) {
					this.voxyUbo = this.pass(target, depth, this.voxyUbo, source, voxy.projection(), voxy.zeroToOne(), voxy.clearDepth(), "Voxy");
				}
			}

			IrisCompat.DhDepth dh = IrisCompat.dhDepth();
			if (dh != null) {
				// Iris draws DH's terrain with the game's own depth conventions (reversed, cleared to 0).
				boolean zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
				this.dhUbo = this.pass(target, depth, this.dhUbo, dh.depth(), dh.projection(), zeroToOne, 0.0F, "Distant Horizons");
			}
		} catch (RuntimeException | LinkageError e) {
			this.broken = true;
			LOGGER.warn("Nimbus Clouds could not bring the distant terrain's depth over the shader pack: the clouds may cover it", e);
			this.close();
		}
	}

	/** One source's depth moved to the game's projection and kept where closer. Returns its uniform buffer. */
	private MappableRingBuffer pass(
		RenderTarget target, GpuTextureView depth, @Nullable MappableRingBuffer ubo, GpuTextureView source, Matrix4fc projection, boolean zeroToOne,
		float clearDepth, String name
	) {
		if (ubo == null) {
			ubo = new MappableRingBuffer(() -> "Nimbus " + name + " depth UBO", USAGE_UBO, UBO_SIZE);
		}

		ubo.rotate();
		try (GpuBufferSlice.MappedView view = ubo.currentBuffer().map(false, true)) {
			Std140Builder.intoBuffer(view.data())
				.putMat4f(new Matrix4f(projection).invert())
				.putVec4(zeroToOne ? 1.0F : 0.0F, clearDepth, RenderSystem.getDevice().getDeviceInfo().isZZeroToOne() ? 1.0F : 0.0F, 0.0F)
				.putVec4(target.width, target.height, 0.0F, 0.0F);
		}

		try (RenderPass pass = RenderSystem.getDevice()
				.createCommandEncoder()
				.createRenderPass(
					() -> "Nimbus " + name + " depth", RenderPassLayouts.COLOR_DEPTH, target.getColorTextureView(), Optional.empty(), depth, OptionalDouble.empty()
				)) {
			RenderSystem.bindDefaultUniforms(pass);
			pass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.LOD_DEPTH_MERGE, pass.activeSubpass()));
			pass.setUniform("LodDepthInfo", ubo.currentBuffer());
			pass.setUniform("LodDepth", source, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
			pass.draw(3, 1, 0, 0);
		}

		if (this.announced.add(name)) {
			LOGGER.info("Nimbus Clouds: {}'s terrain depth brought over the shader pack ({}x{})", name, source.getWidth(0), source.getHeight(0));
		}

		return ubo;
	}

	/** Voxy's depth copied into our texture (resized to match), or null when the game does not run on OpenGL. */
	private @Nullable GpuTextureView copyOf(VoxyCompat.LodDepth lod) {
		if (this.copy == null || this.copy.getWidth(0) != lod.width() || this.copy.getHeight(0) != lod.height()) {
			this.close();
			this.copy = RenderSystem.getDevice().createTexture(
				() -> "Nimbus Voxy depth", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.D24_UNORM_S8_UINT, lod.width(), lod.height(), 1, 1
			);
			this.copyView = RenderSystem.getDevice().createTextureView(this.copy);
		}

		int id = glId(this.copy);
		if (id <= 0) {
			this.broken = true;
			LOGGER.info("Nimbus Clouds: not on OpenGL, Voxy's terrain depth is not brought over the shader pack");
			return null;
		}

		GL43C.glCopyImageSubData(lod.glTexture(), GL_TEXTURE_2D, 0, 0, 0, 0, id, GL_TEXTURE_2D, 0, 0, 0, 0, lod.width(), lod.height(), 1);
		return this.copyView;
	}

	/** The OpenGL name of one of the game's textures (its OpenGL texture class is not public here), or -1. */
	private static int glId(GpuTexture texture) {
		try {
			java.lang.reflect.Method method = texture.getClass().getMethod("glId");
			method.setAccessible(true);
			return (Integer) method.invoke(texture);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return -1;
		}
	}

	void close() {
		if (this.copyView != null) {
			this.copyView.close();
			this.copyView = null;
		}

		if (this.copy != null) {
			this.copy.close();
			this.copy = null;
		}
	}
}
