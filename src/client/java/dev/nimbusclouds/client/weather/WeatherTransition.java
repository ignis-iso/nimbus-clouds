package dev.nimbusclouds.client.weather;

import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.mixin.LevelAccessor;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jspecify.annotations.Nullable;

/**
 * How the weather changes on screen, on the client only (the server's weather, and what it does to
 * the world, are untouched).
 * <p>
 * The server turns rain on and off over five seconds. Here the clouds come first: when the server
 * starts the rain they thicken and darken over about 45 seconds, and the rain only starts once they
 * are mostly in, then grows over about half a minute. When it stops, the rain thins out over about
 * 20 seconds and the clouds take a couple of minutes to break up. The level's own rain and thunder
 * levels are set to these, so everything the game draws or plays for the weather (the falling rain,
 * the sky, the light, the sounds) follows the same pace.
 * <p>
 * Besides rain there are overcast spells: grey, fully clouded skies that do not rain, drawn from the
 * world's clock (so everyone sees the same), a few game hours long. Rain clouds count as overcast too.
 */
public final class WeatherTransition {
	/** Per tick, as a share of the whole change: clouds in over 45 s, out over 2 min. */
	private static final float CLOUDS_IN = 1.0F / 900.0F;
	private static final float CLOUDS_OUT = 1.0F / 2400.0F;
	/** The rain itself: in over 30 s once the clouds are there, out over 20 s. */
	private static final float RAIN_IN = 1.0F / 600.0F;
	private static final float RAIN_OUT = 1.0F / 400.0F;
	private static final float THUNDER_IN = 1.0F / 500.0F;
	private static final float THUNDER_OUT = 1.0F / 400.0F;
	/** Overcast spells come and go over about a minute (the clock already changes them slowly). */
	private static final float OVERCAST_RATE = 1.0F / 1200.0F;
	/** The weather a level starts with (joining, changing dimension) is taken as it is, not faded in. */
	private static final int SNAP_TICKS = 60;

	private static @Nullable ClientLevel level;
	private static int age;
	private static float serverRain;
	private static float serverThunder;
	private static float clouds;
	private static float cloudsO;
	private static float cloudThunder;
	private static float cloudThunderO;
	private static float rain;
	private static float thunder;
	private static float overcast = -1.0F;
	private static float overcastO;

	private WeatherTransition() {
	}

	private static boolean smooth() {
		return NimbusConfig.get().smoothWeather && NimbusCloudRenderer.enabled();
	}

	private static void track(ClientLevel l) {
		if (level != l) {
			level = l;
			age = 0;
			overcast = -1.0F;
		}
	}

	/** The server's rain level, from its packet: where the weather is headed. */
	public static void serverRain(ClientLevel l, float value) {
		track(l);
		serverRain = Math.clamp(value, 0.0F, 1.0F);
		if (!smooth() || age < SNAP_TICKS) {
			rain = serverRain;
			clouds = cloudsO = serverRain;
			apply(l, true);
		}
	}

	/** The server's thunder level, from its packet. */
	public static void serverThunder(ClientLevel l, float value) {
		track(l);
		serverThunder = Math.clamp(value, 0.0F, 1.0F);
		if (!smooth() || age < SNAP_TICKS) {
			thunder = serverThunder;
			cloudThunder = cloudThunderO = serverThunder;
			apply(l, true);
		}
	}

	/** Call at the end of each client tick. */
	public static void tick(Minecraft minecraft) {
		ClientLevel l = minecraft.level;
		if (l == null) {
			level = null;
			return;
		}

		track(l);
		age++;
		cloudsO = clouds;
		cloudThunderO = cloudThunder;
		overcastO = overcast;
		if (smooth()) {
			// The clouds lead and trail the rain: in before it, out after it.
			clouds = approach(clouds, Math.max(serverRain, rain), serverRain > clouds ? CLOUDS_IN : CLOUDS_OUT);
			cloudThunder = approach(cloudThunder, Math.max(serverThunder, thunder), serverThunder > cloudThunder ? CLOUDS_IN : CLOUDS_OUT);
			float rainTarget = serverRain * smoothstep(0.4F, 0.9F, clouds);
			rain = approach(rain, rainTarget, rainTarget > rain ? RAIN_IN : RAIN_OUT);
			thunder = approach(thunder, serverThunder, serverThunder > thunder ? THUNDER_IN : THUNDER_OUT);
		} else {
			clouds = rain = serverRain;
			cloudThunder = thunder = serverThunder;
		}

		// Overcast spells are the clouds' own: none while Nimbus is off.
		float spell = NimbusCloudRenderer.enabled() ? scheduledOvercast(l.getDefaultClockTime()) : 0.0F;
		overcast = overcast < 0.0F || !smooth() ? spell : approach(overcast, spell, OVERCAST_RATE);
		if (overcastO < 0.0F) {
			overcastO = overcast;
		}

		apply(l, false);
	}

	/** Sets the level's rain and thunder to what is shown; {@code snap} also sets the previous tick's. */
	private static void apply(ClientLevel l, boolean snap) {
		LevelAccessor access = (LevelAccessor) l;
		access.nimbusclouds$setORainLevel(snap ? rain : access.nimbusclouds$getRainLevel());
		access.nimbusclouds$setRainLevel(rain);
		access.nimbusclouds$setOThunderLevel(snap ? thunder : access.nimbusclouds$getThunderLevel());
		access.nimbusclouds$setThunderLevel(thunder);
	}

	/** How much the clouds are those of the rain, 0..1: ahead of the rain when it starts, behind it when it stops. */
	public static float cloudRain(float partialTicks) {
		return cloudsO + (clouds - cloudsO) * partialTicks;
	}

	/** The thunderstorm's share of the clouds, 0..1, paced like {@link #cloudRain}. */
	public static float cloudThunder(float partialTicks) {
		return (cloudThunderO + (cloudThunder - cloudThunderO) * partialTicks) * cloudRain(partialTicks);
	}

	/** How overcast the sky is, 0..1: an overcast spell, or the rain clouds. */
	public static float overcast(float partialTicks) {
		float spell = overcast < 0.0F ? 0.0F : overcastO + (overcast - overcastO) * partialTicks;
		return Math.max(spell, cloudRain(partialTicks));
	}

	/**
	 * How calm an overcast sky is, 0..1: the part of the overcast that is a dry spell and not rain
	 * clouds. A layered grey sky is stable air: no storm cells or towers grow in it, and it does not rain.
	 */
	public static float calm(float partialTicks) {
		float spell = overcast < 0.0F ? 0.0F : overcastO + (overcast - overcastO) * partialTicks;
		return Math.max(0.0F, spell - cloudRain(partialTicks));
	}

	/**
	 * Overcast spells from the world's clock, 0..1: slowly varying noise over half-days, cut so that
	 * about the configured share of the time is overcast, with a soft edge of a game hour or two.
	 */
	static float scheduledOvercast(long clock) {
		double share = NimbusConfig.get().overcastDays;
		if (share <= 0.0) {
			return 0.0F;
		}

		double t = clock / 12000.0;
		double n = 0.7 * valueNoise(t, 11) + 0.3 * valueNoise(t * 2.7, 12);
		// The noise bunches up in the middle: map the share to a threshold that roughly keeps it.
		double threshold = 0.5 + 0.42 * (0.5 - share) * 2.0;
		return (float) smoothstep(threshold - 0.06, threshold + 0.06, n);
	}

	private static double valueNoise(double t, int salt) {
		long i = (long) Math.floor(t);
		double f = t - i;
		f = f * f * (3.0 - 2.0 * f);
		return hash(i, salt) + (hash(i + 1, salt) - hash(i, salt)) * f;
	}

	private static double hash(long i, int salt) {
		long h = i * 0x9E3779B97F4A7C15L + salt * 0xC2B2AE3D27D4EB4FL;
		h = (h ^ (h >>> 31)) * 0xBF58476D1CE4E5B9L;
		h ^= h >>> 29;
		return (h & 0xFFFFFF) / (double) 0xFFFFFF;
	}

	private static float approach(float value, float target, float step) {
		return value < target ? Math.min(target, value + step) : Math.max(target, value - step);
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.clamp((x - edge0) / (edge1 - edge0), 0.0F, 1.0F);
		return t * t * (3.0F - 2.0F * t);
	}

	private static double smoothstep(double edge0, double edge1, double x) {
		double t = Math.clamp((x - edge0) / (edge1 - edge0), 0.0, 1.0);
		return t * t * (3.0 - 2.0 * t);
	}

	public static String describe() {
		return String.format(
			Locale.ROOT, "weather[server=%.2f/%.2f clouds=%.2f rain=%.2f thunder=%.2f overcast=%.2f]",
			serverRain, serverThunder, clouds, rain, thunder, overcast(1.0F)
		);
	}
}
