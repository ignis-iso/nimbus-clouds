package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Iris support. A shader pack replaces the program of every render pipeline it knows; ours is not
 * one of them, so Iris drops our draws inside the world passes. While a pack is active, Nimbus
 * either draws over the pack's finished frame ({@code GameRendererMixin}) or, with the
 * "clouds with shader packs" setting off, steps aside for the pack. See docs/COMPATIBILIDADE.md.
 */
public final class IrisCompat {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("iris");
	private static boolean broken;
	private static boolean dhBroken = !LOADED || !FabricLoader.getInstance().isModLoaded("distanthorizons");
	private static Method dhCurrent;
	private static Method dhDepthTexture;
	private static Method dhProjection;

	/** Distant Horizons' terrain depth as a shader pack draws it, and the projection it was drawn with. */
	public record DhDepth(GpuTextureView depth, Matrix4fc projection) {
	}

	private IrisCompat() {
	}

	public static boolean shaderPackInUse() {
		if (!LOADED || broken) {
			return false;
		}

		try {
			return IrisApi.getInstance().isShaderPackInUse();
		} catch (LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not ask Iris whether a shader pack is in use", e);
			return false;
		}
	}

	/**
	 * Distant Horizons' opaque terrain depth while a shader pack draws it (Iris 1.12 and later), or null.
	 * Iris has DH draw into a depth of Iris's own, which the game's depth never sees: whatever is drawn
	 * over the pack's finished frame would take that terrain for open sky. Read by reflection.
	 */
	public static @Nullable DhDepth dhDepth() {
		if (dhBroken || !shaderPackInUse()) {
			return null;
		}

		try {
			if (dhCurrent == null) {
				Class<?> internal = Class.forName("net.irisshaders.iris.compat.dh.DHCompatInternal");
				dhDepthTexture = internal.getMethod("getDepthTexture", boolean.class);
				dhProjection = Class.forName("net.irisshaders.iris.compat.dh.DHCompat").getMethod("getProjection");
				dhCurrent = internal.getMethod("current");
			}

			Object current = dhCurrent.invoke(null);
			if (current == null) {
				return null;
			}

			Object depth = dhDepthTexture.invoke(current, true);
			Object projection = dhProjection.invoke(null);
			if (!(depth instanceof GpuTextureView view) || view.isClosed() || !(projection instanceof Matrix4f matrix)) {
				return null;
			}

			return new DhDepth(view, new Matrix4f(matrix));
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			dhBroken = true;
			LOGGER.warn("Nimbus Clouds could not read Distant Horizons' depth from Iris: with a shader pack the clouds may cover its terrain", e);
			return null;
		}
	}
}
