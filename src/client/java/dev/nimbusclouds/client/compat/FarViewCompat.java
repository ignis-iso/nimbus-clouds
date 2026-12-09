package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import java.lang.reflect.Method;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Sprez's Far View (mod id {@code sprezfarview}, also bundled with Sprez's Realistic Terrain
 * Generator) draws the land past the loaded chunks straight from the world's generator.
 *
 * <p>Read here by reflection, since it has no Maven artifact: whether it is drawing and how far, so
 * the distant clouds reach as far as its land and stay over it; and, in singleplayer, the same
 * ground heights it draws (its {@code FarSource}), which are far quicker to ask for than the
 * generator itself. Any mismatch just turns this off.
 */
public final class FarViewCompat {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("sprezfarview");
	/** Ints per column in a {@code FarColumns} block, and where the ground and water heights are. */
	private static final int INTS = 16;
	private static final int GROUND = 0;
	private static final int WATER = 2;

	private static Method active;
	private static Method settings;
	private static Method distance;
	private static Method find;
	private static Method foundSource;
	private static Method lod;
	private static Method columns;
	private static boolean broken = !LOADED;

	private FarViewCompat() {
	}

	/** Heights of a square of columns: {@code n × n}, x fastest, {@code step} blocks apart, from {@code (x0, z0)}. */
	public interface Heights {
		int[] block(int x0, int z0, int n, int step);
	}

	private static void resolve() throws ReflectiveOperationException {
		if (active != null) {
			return;
		}

		Class<?> farView = Class.forName("net.sprezmods.farview.FarView");
		Class<?> farSettings = Class.forName("net.sprezmods.farview.FarSettings");
		Class<?> farSources = Class.forName("net.sprezmods.farview.FarSources");
		Class<?> found = Class.forName("net.sprezmods.farview.FarSources$Found");
		Class<?> source = Class.forName("net.sprezmods.farview.api.FarSource");
		Class<?> farColumns = Class.forName("net.sprezmods.farview.api.FarColumns");
		Method settingsGet = farSettings.getMethod("get");
		Method settingsDistance = farSettings.getDeclaredMethod("distance");
		settingsDistance.setAccessible(true);
		Method sourcesFind = farSources.getDeclaredMethod("find", ServerLevel.class);
		sourcesFind.setAccessible(true);
		Method foundGet = found.getDeclaredMethod("source");
		foundGet.setAccessible(true);
		lod = source.getMethod("lod", int.class, int.class, int.class, int.class);
		columns = farColumns.getMethod("columns");
		settings = settingsGet;
		distance = settingsDistance;
		find = sourcesFind;
		foundSource = foundGet;
		active = farView.getMethod("active");
	}

	private static void fail(String what, Throwable e) {
		broken = true;
		LOGGER.warn("Nimbus Clouds could not read Sprez's Far View ({}); distant clouds ignore it", what, e);
	}

	/** Far View's reach in blocks, or 0 when it is absent or not drawing. */
	public static int renderDistanceBlocks() {
		if (broken) {
			return 0;
		}

		try {
			resolve();
			if (!(Boolean) active.invoke(null)) {
				return 0;
			}

			return (Integer) distance.invoke(settings.invoke(null)) * 16;
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			fail("its render distance", e);
			return 0;
		}
	}

	/**
	 * The ground heights Far View draws for this level (the world generator's, or a mod's such as
	 * SRTG's), or null without Far View. Safe to call off the server thread, as Far View does.
	 */
	public static @Nullable Heights heights(ServerLevel level) {
		if (broken) {
			return null;
		}

		try {
			resolve();
			Object found = find.invoke(null, level);
			Object source = found == null ? null : foundSource.invoke(found);
			if (source == null) {
				return null;
			}

			return (x0, z0, n, step) -> {
				try {
					int[] data = (int[]) columns.invoke(lod.invoke(source, x0, z0, n, step));
					int[] out = new int[n * n];
					for (int k = 0; k < out.length; k++) {
						out[k] = Math.max(data[k * INTS + GROUND], data[k * INTS + WATER]);
					}

					return out;
				} catch (ReflectiveOperationException e) {
					throw new IllegalStateException(e);
				}
			};
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			fail("its ground heights", e);
			return null;
		}
	}
}
