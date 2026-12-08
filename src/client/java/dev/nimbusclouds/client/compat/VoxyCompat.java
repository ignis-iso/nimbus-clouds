package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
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

	private VoxyCompat() {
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
