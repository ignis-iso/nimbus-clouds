package dev.nimbusclouds.client.weather;

import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import java.util.List;
import java.util.ListIterator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * Weather that follows the clouds, on the client only (it changes what is drawn and heard, never the
 * world):
 * <ul>
 *   <li>rain and snow start at the base of the clouds, so nothing falls above them;</li>
 *   <li>in clear weather it rains under storm cells and the tallest towers, and nowhere else;</li>
 *   <li>above the clouds the sky is clear and sunny even while it rains below;</li>
 *   <li>rain comes in strengths ({@link #intensityAt}): a drizzle under a thin shower, a downpour under a
 *   storm or in a thunderstorm, drawn with fewer or more drops (and splashes);</li>
 *   <li>whether it rains or snows is decided by the climate where it lands, not at the camera's height.</li>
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
	/** How hard it rains where it rains around the camera, 0..1, eased (see {@link #intensityAt}). */
	private static float localIntensity;
	/** Share of the sky within a few hundred blocks covered by low clouds, eased. */
	private static float cloudCover;
	/** How damp the air is: soaks up quickly while it rains, dries over a few game hours after. */
	private static float wetness = -1.0F;
	/** Cloud cover is sampled this far around the camera, this finely. */
	private static final int COVER_RADIUS = 240;
	private static final int COVER_STEP = 80;

	private LocalWeather() {
	}

	private static boolean on() {
		return NimbusConfig.get().localWeather && NimbusCloudRenderer.enabled();
	}

	private static boolean levels() {
		return NimbusConfig.get().rainLevels && NimbusCloudRenderer.enabled();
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

		// A dry overcast spell does not rain, whatever the towers in it look like.
		target *= 1.0F - WeatherTransition.calm(1.0F);
		localRain += (target - localRain) * 0.05F;
		if (localRain < 0.001F) {
			localRain = 0.0F;
		}

		ClientLevel level = minecraft.level;
		if (level == null) {
			wetness = -1.0F;
			return;
		}

		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		// How hard it rains around the camera, where it rains at all.
		int radius = minecraft.options.weatherRadius().get();
		float sum = 0.0F;
		int raining = 0;
		for (int dz = -radius; dz <= radius; dz += Math.max(1, radius / 2)) {
			for (int dx = -radius; dx <= radius; dx += Math.max(1, radius / 2)) {
				float i = intensityAt(level, (int) Math.floor(camera.x) + dx, (int) Math.floor(camera.z) + dz);
				if (i > 0.0F) {
					sum += i;
					raining++;
				}
			}
		}

		float intensity = raining > 0 ? sum / raining : localIntensity;
		localIntensity += (intensity - localIntensity) * 0.03F;

		int covered = 0;
		int samples = 0;
		for (int dz = -COVER_RADIUS; dz <= COVER_RADIUS; dz += COVER_STEP) {
			for (int dx = -COVER_RADIUS; dx <= COVER_RADIUS; dx += COVER_STEP) {
				samples++;
				if (NimbusCloudRenderer.cloudAt(camera.x + dx, camera.z + dz)) {
					covered++;
				}
			}
		}

		// The server's rain clouds count as an overcast sky.
		float cover = Math.max(covered / (float) samples, level.getRainLevel(1.0F));
		cloudCover += (cover - cloudCover) * 0.02F;

		float rain = rainLevel(level, 1.0F);
		if (wetness < 0.0F) {
			wetness = rain;
		}

		// Soaks up in about 20 seconds of rain; dries out over about three game hours.
		wetness += (rain - wetness) / (rain > wetness ? 400.0F : 3600.0F);
	}

	/**
	 * How hard it rains (or snows) on this column, 0..1: about 0.25 is a drizzle, 0.45 steady rain,
	 * 0.7 heavy rain and 1 a downpour. 0 where it does not rain. Under the server's rain the strength
	 * drifts in broad bands that move over the land, and thunder makes all of it heavier; showers and
	 * storm cells pour by how deep they are.
	 */
	public static float intensityAt(ClientLevel level, int x, int z) {
		float cloud = on() ? NimbusCloudRenderer.cloudRainAt(x + 0.5, z + 0.5) * (1.0F - WeatherTransition.calm(1.0F)) : 0.0F;
		float server = level.getRainLevel(1.0F);
		if (server > GLOBAL_RAIN || !on() && server > 0.0F) {
			float base = 0.45F + 0.35F * level.getThunderLevel(1.0F);
			float bands = levels() ? 0.55F + 0.9F * bands(x, z, level.getGameTime()) : 1.0F;
			cloud = Math.max(cloud, Math.min(1.0F, base * bands));
		}

		return cloud;
	}

	/** Slowly moving bands of heavier and lighter rain, 0..1. */
	private static float bands(int x, int z, long gameTime) {
		double t = gameTime / 1200.0;
		return (float) (valueNoise(x / 320.0 + t * 0.7, z / 320.0 - t * 0.3) * 0.65 + valueNoise(x / 90.0 - t * 1.3, z / 90.0 + t) * 0.35);
	}

	private static double valueNoise(double x, double z) {
		int i = (int) Math.floor(x);
		int j = (int) Math.floor(z);
		double fx = x - i;
		double fz = z - j;
		fx = fx * fx * (3.0 - 2.0 * fx);
		fz = fz * fz * (3.0 - 2.0 * fz);
		double a = lattice(i, j) + (lattice(i + 1, j) - lattice(i, j)) * fx;
		double b = lattice(i, j + 1) + (lattice(i + 1, j + 1) - lattice(i, j + 1)) * fx;
		return a + (b - a) * fz;
	}

	private static double lattice(int i, int j) {
		int h = i * 374_761_393 + j * 668_265_263;
		h = (h ^ (h >>> 13)) * 1_274_126_177;
		return ((h ^ (h >>> 16)) & 0xFFFF) / 65535.0;
	}

	/** Share of the sky around the camera covered by low clouds (or the server's rain clouds), 0..1. */
	public static float cloudCover() {
		return cloudCover;
	}

	/** How damp the air is around the camera, 0..1: high while it rains and for a few game hours after. */
	public static float wetness() {
		return Math.max(0.0F, wetness);
	}

	/** The rain level the weather effects use: the server's, or the local showers when stronger. */
	public static float rainLevel(ClientLevel level, float partialTicks) {
		float vanilla = level.getRainLevel(partialTicks);
		return on() ? Math.max(vanilla, localRain) : vanilla;
	}

	/** The rain level the falling rain is drawn with: a drizzle's drops are fainter than a downpour's. */
	public static float effectLevel(ClientLevel level, float partialTicks) {
		float rain = rainLevel(level, partialTicks);
		return levels() ? rain * (0.6F + 0.4F * Math.min(1.0F, localIntensity / 0.6F)) : rain;
	}

	/**
	 * The rain level the splashes are counted from (vanilla makes 0.225 × area × level² tries): the
	 * columns where no rain falls are skipped anyway, and a downpour makes up to twice the splashes.
	 */
	public static float splashLevel(ClientLevel level, float partialTicks) {
		float rain = rainLevel(level, partialTicks);
		return levels() ? rain * (float) Math.sqrt(1.0 + doubled(localIntensity)) : rain;
	}

	/** Whether it rains or snows here, from the climate on the ground of this column, not at the camera's height. */
	public static Biome.Precipitation precipitationAt(ClientLevel level, BlockPos pos) {
		if (!on()) {
			return level.getPrecipitationAt(pos);
		}

		int ground = level.getHeight(Heightmap.Types.MOTION_BLOCKING, pos.getX(), pos.getZ());
		return level.getPrecipitationAt(new BlockPos(pos.getX(), ground, pos.getZ()));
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

		return NimbusCloudRenderer.cloudRainAt(x + 0.5, z + 0.5) * (1.0F - WeatherTransition.calm(1.0F));
	}

	/** Share of the columns that get rain at this strength: a third or so in a drizzle, all of them from heavy rain on. */
	private static float kept(float intensity) {
		return intensity <= 0.0F ? 0.0F : Math.min(1.0F, 0.15F + 1.2F * intensity);
	}

	/** Share of the columns that get a second sheet of drops, for rain heavier than heavy. */
	private static float doubled(float intensity) {
		return Math.max(0.0F, Math.min(1.0F, (intensity - 0.7F) / 0.3F));
	}

	private static float columnHash(int x, int z, int salt) {
		int h = x * 73_856_093 ^ z * 19_349_663 ^ salt * 83_492_791;
		h = (h ^ (h >>> 13)) * 0x5bd1e995;
		return ((h ^ (h >>> 15)) & 1023) / 1023.0F;
	}

	/** Highest block rain falls from in this column (the cloud base), or {@link Integer#MAX_VALUE}. */
	private static int rainTop(int x, int z) {
		double base = NimbusCloudRenderer.cloudBaseAt(x + 0.5, z + 0.5);
		return Double.isNaN(base) ? Integer.MAX_VALUE : (int) Math.floor(base);
	}

	/**
	 * Whether this column gets rain: with rain levels, light rain falls on fewer columns than heavy
	 * rain; without, columns at the edge of a shower thin out instead of stopping on a line.
	 */
	private static boolean rainsOnColumn(ClientLevel level, int x, int z) {
		if (levels()) {
			return columnHash(x, z, 0) < kept(intensityAt(level, x, z));
		}

		float rain = columnRain(level, x, z);
		return rain >= 1.0F || columnHash(x, z, 0) < rain * 1.6F;
	}

	/** Whether rain reaches this block (for splashes and sound). */
	public static boolean rainsAt(ClientLevel level, BlockPos pos) {
		return pos.getY() < rainTop(pos.getX(), pos.getZ()) && rainsOnColumn(level, pos.getX(), pos.getZ());
	}

	/**
	 * Drops the rain columns with no rain cloud over them, or thinned out by light rain, cuts the rest at
	 * the cloud base, and gives heavy rain a second sheet of drops (offset, so they fall between the first).
	 * <p>
	 * Vanilla draws every rain column with the same slice of the rain texture, which has empty strips
	 * (one right in its middle): the columns lined up with the camera then join their empty strips into
	 * long straight lanes without a drop, plain to see when looking up. Each column here starts the
	 * texture at its own place across it, so the gaps fall in different places.
	 */
	/** Tests only: keep vanilla's single texture slice, to compare. */
	public static boolean alignedRainTexture = false;

	public static void filter(ClientLevel level, List<WeatherEffectRenderer.ColumnInstance> columns, boolean snow) {
		if (!NimbusCloudRenderer.enabled() || columns.isEmpty()) {
			return;
		}

		boolean levels = levels();
		List<WeatherEffectRenderer.ColumnInstance> extra = null;
		ListIterator<WeatherEffectRenderer.ColumnInstance> it = columns.listIterator();
		while (it.hasNext()) {
			WeatherEffectRenderer.ColumnInstance c = it.next();
			int top = Math.min(c.topY(), rainTop(c.x(), c.z()));
			if (top <= c.bottomY() || !rainsOnColumn(level, c.x(), c.z())) {
				it.remove();
				continue;
			}

			float u = snow || alignedRainTexture ? c.uOffset() : columnHash(c.x(), c.z(), 3);
			if (top != c.topY() || u != c.uOffset()) {
				c = new WeatherEffectRenderer.ColumnInstance(c.x(), c.z(), c.bottomY(), top, u, c.vOffset(), c.lightCoords());
				it.set(c);
			}

			if (levels && columnHash(c.x(), c.z(), 1) < doubled(intensityAt(level, c.x(), c.z()))) {
				if (extra == null) {
					extra = new java.util.ArrayList<>();
				}

				float phase = 0.35F + 0.3F * columnHash(c.x(), c.z(), 2);
				extra.add(new WeatherEffectRenderer.ColumnInstance(
					c.x(), c.z(), c.bottomY(), c.topY(), c.uOffset() + phase, c.vOffset() + phase, c.lightCoords()
				));
			}
		}

		if (extra != null) {
			columns.addAll(extra);
		}
	}

	public static float debugLocalRain() {
		return localRain;
	}

	public static String debugState() {
		return String.format(java.util.Locale.ROOT, "rain=%.2f intensity=%.2f cover=%.2f wet=%.2f", localRain, localIntensity, cloudCover, Math.max(0.0F, wetness));
	}
}
