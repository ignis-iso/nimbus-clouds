package dev.nimbusclouds.client.weather;

import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;

/**
 * Lightning inside the clouds, on the client only: flashes that light storm clouds from within, and
 * the thunder that follows them.
 * <ul>
 *   <li>Flashes strike in thunderstorms (anywhere under the server's thunder), in storm cells and in
 *   giant cumulonimbus, more often the stormier it is.</li>
 *   <li>Each flash is one to four strokes a few hundredths of a second long, a fraction of a second
 *   apart, as real lightning flickers. Most are weak, a few are strong.</li>
 *   <li>A flash shows only by how much brighter it is than the daylight around it: at night every
 *   flash lights up its cloud, by day only the strongest show, and in the gloom under a thunderstorm
 *   most of them do.</li>
 *   <li>Thunder comes after the flash by its distance (sound covers about 343 blocks a second), quieter
 *   and deeper the farther away it struck. The thunder of the game's own lightning bolts waits too.</li>
 * </ul>
 */
public final class Lightning {
	/** Flashes lit at once (the clouds' shader takes this many). */
	public static final int MAX_FLASHES = 4;
	/** Speed of sound, in blocks (metres) per second. */
	private static final double SOUND_SPEED = 343.0;
	/** Flashes strike within this distance of the camera, at most. */
	private static final double REACH = 6000.0;
	/** Thunder from farther than this is not heard. */
	private static final double HEARD = 6000.0;
	/** How much of a flash the daylight drowns out, per unit of daylight (the clouds' brightness). */
	private static final float DAYLIGHT = 0.9F;

	/** Tests only: flashes stay at full strength and never end, and no new ones strike on their own. */
	public static volatile boolean holdForTests;
	private static final RandomSource RANDOM = RandomSource.create();
	private static final List<Flash> FLASHES = new ArrayList<>();
	private static int lastThunderDelay = -1;
	private static long ticks;
	private static int struck;

	/** A flash: where (world), how strong, when (ticks), and its strokes (start, in ticks after it). */
	private record Flash(double x, double y, double z, float strength, long start, float[] strokes) {
		/** Brightness at this moment, 0..strength. */
		float brightness(float age) {
			float b = 0.0F;
			for (float s : this.strokes) {
				if (age >= s) {
					// A stroke is a sharp peak that dies in a few hundredths of a second...
					b = Math.max(b, (float) Math.exp(-(age - s) / 0.9F));
				}
			}

			// ...over the faint glow of the current that keeps flowing between them.
			float last = this.strokes[this.strokes.length - 1];
			if (age >= 0.0F && age < last + 2.0F) {
				b = Math.max(b, 0.12F);
			}

			return b * this.strength;
		}

		float end() {
			return this.strokes[this.strokes.length - 1] + 6.0F;
		}
	}

	private Lightning() {
	}

	private static boolean on() {
		return NimbusConfig.get().lightning && NimbusCloudRenderer.enabled();
	}

	/** Call at the end of each client tick. */
	public static void tick(Minecraft minecraft) {
		ticks++;
		if (holdForTests) {
			return;
		}

		FLASHES.removeIf(f -> ticks - f.start > f.end());
		ClientLevel level = minecraft.level;
		if (level == null || !on() || minecraft.isPaused()) {
			return;
		}

		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		double bottom = NimbusCloudRenderer.deckBottomY();
		if (Double.isNaN(bottom)) {
			return;
		}

		// A few tries a tick at a random spot within reach; a storm there strikes now and then.
		float thunder = level.getThunderLevel(1.0F);
		for (int i = 0; i < 3; i++) {
			double r = REACH * Math.sqrt(RANDOM.nextDouble());
			double a = RANDOM.nextDouble() * Math.PI * 2.0;
			double x = camera.x + Math.cos(a) * r;
			double z = camera.z + Math.sin(a) * r;
			float[] storm = NimbusCloudRenderer.stormAt(x, z);
			double chance = 0.0;
			double low = bottom + 20.0;
			double high = bottom + NimbusConfig.get().thickness;
			if (storm != null) {
				// Strong cells and the giants' towers flicker often, weaker cells now and then.
				chance = 0.002 + 0.012 * storm[0] * storm[0];
				low = storm[1] + 0.25 * (storm[2] - storm[1]);
				high = storm[1] + 0.8 * (storm[2] - storm[1]);
			}

			// Under the server's thunder the whole sky is a storm.
			// About fifteen flashes a minute within reach, most of them far off.
			chance = Math.max(chance, 0.004 * thunder);
			if (RANDOM.nextDouble() < chance) {
				strike(minecraft, x, low + RANDOM.nextDouble() * Math.max(1.0, high - low), z, weakOrStrong());
			}
		}
	}

	/** Mostly weak flashes, now and then a strong one (strength 0.3..1.4). */
	private static float weakOrStrong() {
		float r = RANDOM.nextFloat();
		return 0.3F + 1.1F * r * r * r;
	}

	/** A flash at this spot, and its thunder. */
	public static void strike(Minecraft minecraft, double x, double y, double z, float strength) {
		if (FLASHES.size() >= MAX_FLASHES) {
			FLASHES.removeFirst();
		}

		int count = 1 + RANDOM.nextInt(4);
		float[] strokes = new float[count];
		for (int i = 1; i < count; i++) {
			strokes[i] = strokes[i - 1] + 1.0F + RANDOM.nextFloat() * 3.5F;
		}

		FLASHES.add(new Flash(x, y, z, strength, ticks, strokes));
		struck++;
		thunder(minecraft, x, y, z, strength);
	}

	/** The thunder of a flash inside the clouds: later, quieter and deeper the farther it struck. */
	private static void thunder(Minecraft minecraft, double x, double y, double z, float strength) {
		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		double dx = x - camera.x;
		double dy = y - camera.y;
		double dz = z - camera.z;
		double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (distance > HEARD) {
			return;
		}

		float volume = (float) (Math.min(1.0, 0.35 + 0.65 * strength) / (1.0 + Math.pow(distance / 700.0, 1.5)));
		if (volume < 0.03F) {
			return;
		}

		// Far thunder is a low rumble: the high notes die out on the way.
		float pitch = (float) (1.0 - 0.35 * Math.min(1.0, distance / 3000.0)) * (0.85F + RANDOM.nextFloat() * 0.15F);
		// Heard from the flash's direction, at the same loudness wherever the sound is placed.
		double scale = 16.0 / Math.max(1.0, distance);
		SoundInstance sound = new SimpleSoundInstance(
			SoundEvents.LIGHTNING_BOLT_THUNDER.location(), SoundSource.WEATHER, volume, pitch, RandomSource.create(RANDOM.nextLong()), false, 0,
			SoundInstance.Attenuation.NONE, camera.x + dx * scale, camera.y + dy * scale, camera.z + dz * scale, false
		);
		play(minecraft, sound, distance);
	}

	/**
	 * The thunder of one of the game's own lightning bolts (it plays at once in vanilla): after the
	 * time sound takes to get here, and the bolt's cloud lights up above it.
	 */
	public static void vanillaBolt(
		ClientLevel level, double x, double y, double z, SoundEvent sound, SoundSource source, float volume, float pitch, boolean distanceDelay
	) {
		Minecraft minecraft = Minecraft.getInstance();
		if (!NimbusCloudRenderer.enabled() || !NimbusConfig.get().thunderDelay) {
			level.playLocalSound(x, y, z, sound, source, volume, pitch, distanceDelay);
		} else {
			double distance = minecraft.gameRenderer.mainCamera().position().distanceTo(new Vec3(x, y, z));
			play(minecraft, new SimpleSoundInstance(sound, source, volume, pitch, RandomSource.create(RANDOM.nextLong()), x, y, z), distance);
		}

		double bottom = NimbusCloudRenderer.deckBottomY();
		if (on() && !Double.isNaN(bottom) && FLASHES.size() < MAX_FLASHES) {
			float[] strokes = {0.0F, 2.0F};
			FLASHES.add(new Flash(x, bottom + 16.0, z, 1.3F, ticks, strokes));
		}
	}

	private static void play(Minecraft minecraft, SoundInstance sound, double distance) {
		int delay = NimbusConfig.get().thunderDelay ? (int) Math.round(distance / SOUND_SPEED * 20.0) : 0;
		lastThunderDelay = delay;
		if (delay > 0) {
			minecraft.getSoundManager().playDelayed(sound, delay);
		} else {
			minecraft.getSoundManager().play(sound);
		}
	}

	/**
	 * The flashes for the clouds' shader: for each of {@link #MAX_FLASHES}, its position relative to
	 * the camera and how much it outshines the daylight (0 = nothing to show).
	 *
	 * @param daylight how bright the clouds are by daylight, 0..1
	 * @param drop     lowers a point by the sky's curve at that horizontal distance, as the clouds are
	 */
	public static float[] uniform(Vec3 camera, float partialTicks, float daylight, java.util.function.DoubleUnaryOperator drop) {
		float[] out = new float[MAX_FLASHES * 4];
		int i = 0;
		for (Flash f : FLASHES) {
			float age = ticks - f.start + partialTicks;
			float shown = (holdForTests ? f.strength : f.brightness(age)) - DAYLIGHT * daylight;
			if (shown <= 0.0F) {
				continue;
			}

			double dx = f.x - camera.x;
			double dz = f.z - camera.z;
			out[i] = (float) dx;
			out[i + 1] = (float) (f.y - camera.y - drop.applyAsDouble(Math.sqrt(dx * dx + dz * dz)));
			out[i + 2] = (float) dz;
			out[i + 3] = Math.min(1.5F, shown);
			i += 4;
		}

		return out;
	}

	/** Tests only: no flashes left. */
	public static void clearForTests() {
		FLASHES.clear();
	}

	public static String describe() {
		return String.format(Locale.ROOT, "lightning[now=%d struck=%d lastThunderDelay=%dt]", FLASHES.size(), struck, lastThunderDelay);
	}
}
