package dev.nimbusclouds.client.weather;

import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.phys.Vec3;

/**
 * The sound of rain falling nearby but not on you: a shower over the next field, a storm cell passing
 * a little way off. The game only plays rain where drops land within a few blocks; this listens to the
 * rain out to about 250 blocks and plays it from its direction, quieter and duller the farther it is.
 * Snow is silent, and so is the rain while it falls on you (the game's own sounds take over).
 */
public final class DistantRainSound {
	private static final int DIRECTIONS = 16;
	private static final int NEAREST = 16;
	private static final int FARTHEST = 256;
	private static final int STEP = 16;
	/** Rain this close counts in full; twice as far, a fifth of it. */
	private static final double HALF_DISTANCE = 48.0;

	private static final RandomSource RANDOM = RandomSource.create();
	private static float loudness;
	private static float pitch = 1.0F;
	private static double dirX;
	private static double dirZ;
	private static int soundTime;
	private static long ticks;

	private DistantRainSound() {
	}

	/** Call at the end of each client tick. */
	public static void tick(Minecraft minecraft) {
		ticks++;
		ClientLevel level = minecraft.level;
		if (level == null || minecraft.isPaused() || !NimbusConfig.get().distantRainSound || !NimbusCloudRenderer.enabled()) {
			loudness = 0.0F;
			return;
		}

		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		if (ticks % 10 == 0) {
			listen(level, camera);
		}

		if (loudness < 0.01F) {
			return;
		}

		// The game's rain sound, at its own cadence (every couple of ticks), from the rain's direction.
		if (RANDOM.nextInt(3) < soundTime++) {
			soundTime = 0;
			SoundInstance sound = new SimpleSoundInstance(
				SoundEvents.WEATHER_RAIN.location(), SoundSource.WEATHER, 0.2F * loudness, pitch * (0.95F + 0.1F * RANDOM.nextFloat()),
				RandomSource.create(RANDOM.nextLong()), false, 0, SoundInstance.Attenuation.NONE, camera.x + dirX * 8.0, camera.y, camera.z + dirZ * 8.0, false
			);
			minecraft.getSoundManager().play(sound);
		}
	}

	/** Where the rain is around the camera, and how loud it is. */
	private static void listen(ClientLevel level, Vec3 camera) {
		// While it rains on the camera the game plays it already: this only adds what is farther off.
		int cx = (int) Math.floor(camera.x);
		int cz = (int) Math.floor(camera.z);
		if (LocalWeather.intensityAt(level, cx, cz) > 0.0F
			&& LocalWeather.precipitationAt(level, BlockPos.containing(camera)) == Biome.Precipitation.RAIN) {
			loudness = 0.0F;
			return;
		}

		double sum = 0.0;
		double sx = 0.0;
		double sz = 0.0;
		double nearest = Double.MAX_VALUE;
		for (int k = 0; k < DIRECTIONS; k++) {
			double a = (k + 0.5) / DIRECTIONS * Math.PI * 2.0;
			double ux = Math.cos(a);
			double uz = Math.sin(a);
			for (int d = NEAREST; d <= FARTHEST; d += STEP) {
				int x = cx + (int) Math.round(ux * d);
				int z = cz + (int) Math.round(uz * d);
				float rain = LocalWeather.intensityAt(level, x, z);
				if (rain <= 0.0F || LocalWeather.precipitationAt(level, new BlockPos(x, (int) camera.y, z)) != Biome.Precipitation.RAIN) {
					continue;
				}

				double w = (0.4 + rain) / (1.0 + Math.pow(d / HALF_DISTANCE, 2.0));
				sum += w;
				sx += ux * w;
				sz += uz * w;
				nearest = Math.min(nearest, d);
			}
		}

		if (sum <= 0.0) {
			loudness = 0.0F;
			return;
		}

		double length = Math.sqrt(sx * sx + sz * sz);
		// Rain all around comes from no one side.
		dirX = length > 1.0E-6 ? sx / length * Math.min(1.0, length / sum * 1.5) : 0.0;
		dirZ = length > 1.0E-6 ? sz / length * Math.min(1.0, length / sum * 1.5) : 0.0;
		// A shower right beside the camera is about as loud as the game's own rain.
		loudness = (float) Math.min(1.0, sum / 3.0);
		// Indoors or underground the rain outside is muffled.
		if (!level.canSeeSky(BlockPos.containing(camera))) {
			loudness *= 0.4F;
		}

		pitch = (float) (1.0 - 0.3 * Math.min(1.0, (nearest - NEAREST) / 160.0));
	}

	public static String describe() {
		return String.format(Locale.ROOT, "distantRain[loud=%.2f pitch=%.2f dir=%.2f,%.2f]", loudness, pitch, dirX, dirZ);
	}
}
