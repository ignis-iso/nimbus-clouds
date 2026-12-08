package dev.nimbusclouds.client.weather;

import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import java.util.List;
import java.util.ListIterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * Weather that follows the clouds, on the client only (it changes what is drawn and heard, never the
 * world):
 * <ul>
 *   <li>rain and snow start at the base of the clouds, so nothing falls above them;</li>
 *   <li>in clear weather it rains under storm cells and the tallest towers, and nowhere else;</li>
 *   <li>above the clouds the sky is clear and sunny even while it rains below.</li>
 * </ul>
 * When the server makes it rain, that wins: it rains everywhere, as in vanilla (still only below the clouds).
 */
public final class LocalWeather {
	/** Above this vanilla rain level the server's weather counts as rain everywhere. */
	private static final float GLOBAL_RAIN = 0.2F;
	/** How far around the camera to look for rain clouds, in blocks, and how finely. */
	private static final int SEARCH_RADIUS = 24;
	private static final int SEARCH_STEP = 4;

	/** Local rain around the camera, eased so showers come and go gently. */
	private static float localRain;

	private LocalWeather() {
	}

	private static boolean on() {
		return NimbusConfig.get().localWeather && NimbusCloudRenderer.enabled();
	}

	/** Call at the end of each client tick. */
	public static void tick(Minecraft minecraft) {
		float target = 0.0F;
		if (minecraft.level != null && on()) {
			Vec3 camera = minecraft.gameRenderer.mainCamera().position();
			for (int dz = -SEARCH_RADIUS; dz <= SEARCH_RADIUS; dz += SEARCH_STEP) {
				for (int dx = -SEARCH_RADIUS; dx <= SEARCH_RADIUS; dx += SEARCH_STEP) {
					target = Math.max(target, NimbusCloudRenderer.cloudRainAt(camera.x + dx, camera.z + dz));
				}
			}
		}

		localRain += (target - localRain) * 0.05F;
		if (localRain < 0.001F) {
			localRain = 0.0F;
		}
	}

	/** The rain level the weather effects use: the server's, or the local showers when stronger. */
	public static float rainLevel(ClientLevel level, float partialTicks) {
		float vanilla = level.getRainLevel(partialTicks);
		return on() ? Math.max(vanilla, localRain) : vanilla;
	}

	/**
	 * How much of the server's weather the sky shows from where the camera is, 0..1: all of it below
	 * the clouds, none once the camera has climbed above the rain clouds' tops.
	 */
	public static float skyWeather() {
		Minecraft minecraft = Minecraft.getInstance();
		if (!on() || minecraft.gameRenderer == null) {
			return 1.0F;
		}

		double bottom = NimbusCloudRenderer.deckBottomY();
		if (Double.isNaN(bottom)) {
			return 1.0F;
		}

		double top = bottom + NimbusConfig.get().thickness * 1.5;
		double f = Math.clamp((minecraft.gameRenderer.mainCamera().position().y - bottom) / (top - bottom), 0.0, 1.0);
		return (float) (1.0 - f * f * (3.0 - 2.0 * f));
	}

	/** The server's rain level as the sky shows it (see {@link #skyWeather()}). */
	public static float skyRainLevel(ClientLevel level, float partialTicks) {
		return level.getRainLevel(partialTicks) * skyWeather();
	}

	/** The server's thunder level as the sky shows it (see {@link #skyWeather()}). */
	public static float skyThunderLevel(ClientLevel level, float partialTicks) {
		return level.getThunderLevel(partialTicks) * skyWeather();
	}

	/** How much of the rain falls on this column, 0..1: 1 when the server rains everywhere. */
	private static float columnRain(ClientLevel level, int x, int z) {
		if (!on() || level.getRainLevel(1.0F) > GLOBAL_RAIN) {
			return 1.0F;
		}

		return NimbusCloudRenderer.cloudRainAt(x + 0.5, z + 0.5);
	}

	/** Highest block rain falls from in this column (the cloud base), or {@link Integer#MAX_VALUE}. */
	private static int rainTop(int x, int z) {
		double base = NimbusCloudRenderer.cloudBaseAt(x + 0.5, z + 0.5);
		return Double.isNaN(base) ? Integer.MAX_VALUE : (int) Math.floor(base);
	}

	/** Columns at the edge of a shower thin out instead of stopping on a line. */
	private static boolean rainsOnColumn(ClientLevel level, int x, int z) {
		float rain = columnRain(level, x, z);
		if (rain >= 1.0F) {
			return true;
		}

		int h = x * 73_856_093 ^ z * 19_349_663;
		h = (h ^ (h >>> 13)) * 0x5bd1e995;
		return ((h ^ (h >>> 15)) & 1023) / 1023.0F < rain * 1.6F;
	}

	/** Whether rain reaches this block (for splashes and sound). */
	public static boolean rainsAt(ClientLevel level, BlockPos pos) {
		return pos.getY() < rainTop(pos.getX(), pos.getZ()) && rainsOnColumn(level, pos.getX(), pos.getZ());
	}

	/** Drops the rain columns with no rain cloud over them and cuts the rest at the cloud base. */
	public static void filter(ClientLevel level, List<WeatherEffectRenderer.ColumnInstance> columns) {
		if (!NimbusCloudRenderer.enabled() || columns.isEmpty()) {
			return;
		}

		ListIterator<WeatherEffectRenderer.ColumnInstance> it = columns.listIterator();
		while (it.hasNext()) {
			WeatherEffectRenderer.ColumnInstance c = it.next();
			int top = Math.min(c.topY(), rainTop(c.x(), c.z()));
			if (top <= c.bottomY() || !rainsOnColumn(level, c.x(), c.z())) {
				it.remove();
			} else if (top != c.topY()) {
				it.set(new WeatherEffectRenderer.ColumnInstance(c.x(), c.z(), c.bottomY(), top, c.uOffset(), c.vOffset(), c.lightCoords()));
			}
		}
	}

	public static float debugLocalRain() {
		return localRain;
	}
}
