package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;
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
}
