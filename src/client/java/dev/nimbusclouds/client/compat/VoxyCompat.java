package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Reads Voxy's render distance, so distant clouds reach as far as Voxy's terrain. Voxy has no
 * API for it, so its config object is read by reflection; any mismatch just turns this off.
 */
public final class VoxyCompat {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("voxy");
	/** Voxy's setting is in sections of 32 chunks (its menu shows {@code value * 32} chunks). */
	private static final int BLOCKS_PER_SECTION = 32 * 16;
	private static Field config;
	private static Field distance;
	private static Method renderingEnabled;
	private static boolean broken = !LOADED;
	private static boolean depthBroken = !LOADED;
	private static Method renderSystem;
	private static Field pipeline;
	private static Method viewport;
	private static Class<?> irisPipeline;
	private static Field depthBuffer;
	private static Field properties;
	private static Method depthTexture;
	private static Field textureId;
	private static Method textureWidth;
	private static Method textureHeight;
	private static Field projection;
	private static Method zeroToOne;
	private static Method clearDepth;

	/**
	 * Voxy's depth of its terrain this frame, when a shader pack draws it: a GL texture of Voxy's
	 * (depth 24 + stencil 8), the projection it was drawn with, whether its depth runs 0..1 in clip
	 * space and what it holds where nothing was drawn.
	 */
	public record LodDepth(int glTexture, int width, int height, Matrix4fc projection, boolean zeroToOne, float clearDepth) {
	}

	private VoxyCompat() {
	}

	/**
	 * Voxy's terrain depth while a shader pack is in use, or null. Without a pack Voxy writes its terrain
	 * into the game's depth and nothing is needed; with one it draws into the pack's buffers and keeps
	 * its depth to itself (it hands it to the pack as {@code vxDepthTexOpaque}), so whatever is drawn
	 * over the pack's finished frame would not know where that terrain is. Read by reflection.
	 */
	public static @Nullable LodDepth irisDepth() {
		if (depthBroken) {
			return null;
		}

		try {
			if (renderSystem == null) {
				Class<?> holder = Class.forName("me.cortex.voxy.client.core.IVoxyRenderSystemHolder");
				Class<?> system = Class.forName("me.cortex.voxy.client.core.VoxyRenderSystem");
				Class<?> abstractPipeline = Class.forName("me.cortex.voxy.client.core.AbstractRenderPipeline");
				Class<?> framebuffer = Class.forName("me.cortex.voxy.client.core.rendering.util.DepthFramebuffer");
				Class<?> texture = Class.forName("me.cortex.voxy.client.core.gl.GlTexture");
				Class<?> view = Class.forName("me.cortex.voxy.client.core.rendering.Viewport");
				Class<?> props = Class.forName("me.cortex.voxy.client.core.RenderProperties");
				irisPipeline = Class.forName("me.cortex.voxy.client.core.IrisVoxyRenderPipeline");
				pipeline = system.getDeclaredField("pipeline");
				pipeline.setAccessible(true);
				viewport = system.getMethod("getViewport");
				depthBuffer = abstractPipeline.getField("fb");
				properties = abstractPipeline.getField("properties");
				depthTexture = framebuffer.getMethod("getDepthTex");
				textureId = texture.getDeclaredField("id");
				textureId.setAccessible(true);
				textureWidth = texture.getMethod("getWidth");
				textureHeight = texture.getMethod("getHeight");
				projection = view.getField("projection");
				zeroToOne = props.getMethod("isZero2One");
				clearDepth = props.getMethod("clearDepth");
				renderSystem = holder.getMethod("getNullable");
			}

			Object system = renderSystem.invoke(null);
			if (system == null) {
				return null;
			}

			Object current = pipeline.get(system);
			Object view = viewport.invoke(system);
			if (current == null || view == null || !irisPipeline.isInstance(current)) {
				return null;
			}

			Object texture = depthTexture.invoke(depthBuffer.get(current));
			Object matrix = projection.get(view);
			if (texture == null || !(matrix instanceof Matrix4f proj)) {
				return null;
			}

			int width = (Integer) textureWidth.invoke(texture);
			int height = (Integer) textureHeight.invoke(texture);
			int id = textureId.getInt(texture);
			if (id <= 0 || width <= 0 || height <= 0) {
				return null;
			}

			Object props = properties.get(current);
			return new LodDepth(id, width, height, new Matrix4f(proj), (Boolean) zeroToOne.invoke(props), (Float) clearDepth.invoke(props));
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			depthBroken = true;
			LOGGER.warn("Nimbus Clouds could not read Voxy's terrain depth: with a shader pack the clouds may cover its terrain", e);
			return null;
		}
	}

	/** Voxy's render distance in blocks, or 0 when Voxy is absent or not rendering. */
	public static int renderDistanceBlocks() {
		if (broken) {
			return 0;
		}

		try {
			if (config == null) {
				Class<?> type = Class.forName("me.cortex.voxy.client.config.VoxyConfig");
				config = type.getField("CONFIG");
				distance = type.getField("sectionRenderDistance");
				renderingEnabled = type.getMethod("isRenderingEnabled");
			}

			Object current = config.get(null);
			if (current == null || !(Boolean) renderingEnabled.invoke(current)) {
				return 0;
			}

			return Math.round(distance.getFloat(current) * BLOCKS_PER_SECTION);
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not read Voxy's render distance", e);
			return 0;
		}
	}
}
