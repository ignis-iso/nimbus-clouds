package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.config.IDhApiConfig;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

/**
 * Distant Horizons support: while Nimbus draws the clouds, DH's own cloud layers are switched off
 * through its API (as an API override, so the player's DH setting is untouched and comes back
 * when Nimbus is off). DH also switches vanilla clouds off; {@code DistantHorizonsCloudsMixin}
 * stops that. See docs/COMPATIBILIDADE.md.
 */
public final class DistantHorizonsCompat {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("distanthorizons");
	/** What we last told DH: null = nothing yet. */
	private static Boolean hidingDhClouds;
	private static boolean broken;

	private DistantHorizonsCompat() {
	}

	public static boolean loaded() {
		return LOADED;
	}

	/** DH's render distance in blocks, or 0 when DH is absent or not rendering. Call on the render thread. */
	public static int renderDistanceBlocks() {
		if (!LOADED || broken) {
			return 0;
		}

		try {
			IDhApiConfig configs = DhApi.Delayed.configs;
			if (configs == null || !Boolean.TRUE.equals(configs.graphics().renderingEnabled().getValue())) {
				return 0;
			}

			Integer chunks = configs.graphics().chunkRenderDistance().getValue();
			return chunks == null ? 0 : chunks * 16;
		} catch (LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not read Distant Horizons' render distance", e);
			return 0;
		}
	}

	/** Call every client tick. DH's config API only exists once DH has initialised. */
	public static void update(boolean nimbusActive) {
		if (!LOADED || broken || Boolean.valueOf(nimbusActive).equals(hidingDhClouds)) {
			return;
		}

		try {
			IDhApiConfig configs = DhApi.Delayed.configs;
			if (configs == null) {
				return;
			}

			var clouds = configs.graphics().genericRendering().cloudRenderingEnabled();
			if (nimbusActive) {
				clouds.setValue(false, "nimbusclouds");
			} else {
				clouds.clearValue();
			}

			hidingDhClouds = nimbusActive;
		} catch (LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not change Distant Horizons' cloud setting", e);
		}
	}
}
