package dev.nimbusclouds.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * User settings, stored as JSON in config/nimbusclouds.json.
 * Every field is clamped by {@link #sanitize()} so a hand-edited file can never break rendering.
 */
public final class NimbusConfig {
	private static final Logger LOGGER = LoggerFactory.getLogger("nimbusclouds");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path PATH = FabricLoader.getInstance().getConfigDir().resolve("nimbusclouds.json");

	private static NimbusConfig instance = new NimbusConfig();
	/** Bumped on every change so the renderer knows it must rebuild the cloud mesh. */
	private static int revision = 0;

	/** Master switch: when off, vanilla clouds are drawn instead. */
	public boolean enabled = true;
	/**
	 * Blocks added to the dimension's vanilla cloud height. The default lifts the overworld's base to
	 * Y 256: at vanilla height the low clouds look too close from sea level.
	 */
	public int heightOffset = 64;
	/** Lowest world Y the cloud base may sit at, whatever the height setting or dimension (0 = no minimum). */
	public int minHeight = 0;
	/** Fraction of the sky covered by clouds in clear weather, 0..1. */
	public double coverage = 0.5;
	/** Thickness of an average cloud, in blocks. Storm towers grow far taller. */
	public int thickness = 96;
	/** Horizontal size of one cloud voxel, in blocks. */
	public int cellWidth = 4;
	/** Vertical size of one cloud voxel, in blocks. */
	public int cellHeight = 4;
	/** Wind speed in blocks per second (doubled in thunderstorms). */
	public double windSpeed = 1.2;
	/** Wind direction in degrees: 0 = towards east (+X), 90 = towards south (+Z). */
	public double windDirection = 20.0;
	/** How much the local wind deviates from the main wind (swirls, clouds going different ways), 0..1. */
	public double windVariation = 0.75;
	/** How strongly converging air piles clouds up so neighbours grow together and merge, 0..1. */
	public double convergence = 0.7;
	/** Format of this file; older files are migrated by {@link #sanitize()}. */
	public int configVersion;
	/** How fast cloud shapes change over time; 0 freezes their shape (they still drift). */
	public double evolutionSpeed = 1.0;
	/** Light and colour clouds by the sun, moon, sunrise and sunset. */
	public boolean sunLighting = true;
	/** Enable travelling storm cells: tall, dark towers that drift with the wind. */
	public boolean storms = true;
	/** How common storm cells are, 0..1. Thunder makes them more common. */
	public double stormFrequency = 0.35;
	/** Clouds climb over hills, form caps over them and part around peaks taller than they can climb. */
	public boolean terrainInteraction = true;
	/**
	 * How much dry biomes (deserts, savannas, badlands: where rain never falls) clear the sky above them,
	 * 0..1: 0 ignores biomes, 1 leaves only the odd small cloud. Cirrus is not affected.
	 */
	public double dryBiomes = 0.85;
	/** Coverage of the mid-level altocumulus layer, 0..1 (0 hides it). Rain turns it into a grey sheet. */
	public double midClouds = 0.3;
	/** Coverage of the high cirrus layer, 0..1 (0 hides it). */
	public double highClouds = 0.4;
	/**
	 * Client-side weather: in clear weather it rains under storm cells and the tallest towers. When the
	 * server makes it rain, it rains everywhere as in vanilla. Rain never falls above the clouds.
	 */
	public boolean localWeather = true;
	/**
	 * Rain (and snow) of varying strength: a drizzle under thin showers, a downpour under storms and in
	 * thunderstorms, with fewer or more drops and splashes. Off: every rain is the same, as in vanilla.
	 */
	public boolean rainLevels = true;
	/**
	 * The weather changes slowly on screen: the clouds thicken before the rain starts and break up
	 * after it stops, and the rain fades in and out. Off: as the server sends it (five seconds).
	 */
	public boolean smoothWeather = true;
	/** Share of the time with an overcast (grey, fully clouded) sky that does not rain, 0..1. */
	public double overcastDays = 0.25;
	/** Lightning inside storm clouds, lighting them up from within (from a distance, at night most of all). */
	public boolean lightning = true;
	/** Thunder arrives after the flash, by its distance (about 3 seconds per kilometre), and fades with it. */
	public boolean thunderDelay = true;
	/** The sound of rain falling nearby, but not on you, from where it falls. */
	public boolean distantRainSound = true;
	/**
	 * With an Iris shader pack: draw Nimbus clouds over the pack's picture (true), or step aside and
	 * leave the clouds to the pack (false).
	 */
	public boolean shaderPackClouds = true;
	/** Visual only: sunlight (and moonlight) dims while a cloud passes in front of the sun. */
	public boolean cloudShade = true;
	/**
	 * Visual only: the ground (and whatever stands on it) darkens under the low clouds and the giant
	 * storms, along the light of the sun or moon, softer under thin clouds. Off with a shader pack.
	 */
	public boolean cloudShadows = true;
	/** Giant cumulonimbus, up to about a kilometre tall with an anvil on top; more with storms and thunder. */
	public boolean giantStorms = true;
	/** Curtains of rain hanging under distant storms and showers. */
	public boolean distantRain = true;
	/** Rare, very high nacreous clouds that shine in rainbow colours at sunrise and sunset. */
	public boolean stratosphericClouds = true;
	/** Cap on cloud view distance, in blocks. The vanilla "Cloud Distance" option also applies. */
	public int maxDistance = 1280;
	/**
	 * Distant clouds: a coarser mesh beyond the detailed one, out to this many blocks (0 = off).
	 * With Distant Horizons or Voxy, their render distance is used instead.
	 */
	public int farDistance = 4096;
	/** Opacity multiplier for clouds, 0.2..1. */
	public double opacity = 1.0;

	// ---- Volumetric fog ----
	/**
	 * Ground fog that pools in valleys, lowlands and over water: after clear, calm nights (thickest at
	 * dawn), in and after rain, under grey skies and on the odd foggy day; more over humid biomes
	 * (swamps, rivers, jungles), none over deserts. Off with an Iris shader pack.
	 */
	public boolean volumetricFog = true;
	/** How dense the fog is, 0..2 (1 is the default look). */
	public double fogIntensity = 1.0;

	public static NimbusConfig get() {
		return instance;
	}

	public static int revision() {
		return revision;
	}

	public static void load() {
		if (Files.exists(PATH)) {
			try (Reader reader = Files.newBufferedReader(PATH)) {
				NimbusConfig loaded = GSON.fromJson(reader, NimbusConfig.class);
				if (loaded != null) {
					instance = loaded;
				}
			} catch (IOException | JsonParseException e) {
				LOGGER.warn("Could not read {}, using defaults", PATH, e);
				instance = new NimbusConfig();
			}
		}

		instance.sanitize();
		save();
	}

	/** Takes in changes made to the fields without writing the file (the profiling script uses it). */
	public static void applyUnsaved() {
		instance.sanitize();
		revision++;
	}

	public static void save() {
		instance.sanitize();
		revision++;
		try {
			Files.createDirectories(PATH.getParent());
			try (Writer writer = Files.newBufferedWriter(PATH)) {
				GSON.toJson(instance, writer);
			}
		} catch (IOException e) {
			LOGGER.warn("Could not write {}", PATH, e);
		}
	}

	public static void resetToDefaults() {
		instance = new NimbusConfig();
		save();
	}

	private void sanitize() {
		this.heightOffset = clamp(this.heightOffset, -128, 256);
		this.minHeight = this.minHeight <= 0 ? 0 : clamp(this.minHeight, 16, 448);
		this.coverage = clamp(this.coverage, 0.0, 1.0);
		this.thickness = clamp(this.thickness, 16, 160);
		this.cellWidth = clamp(this.cellWidth, 2, 16);
		this.cellHeight = clamp(this.cellHeight, 2, 8);
		this.windSpeed = clamp(this.windSpeed, 0.0, 10.0);
		this.windDirection = ((this.windDirection % 360.0) + 360.0) % 360.0;
		this.evolutionSpeed = clamp(this.evolutionSpeed, 0.0, 5.0);
		this.windVariation = clamp(this.windVariation, 0.0, 1.0);
		this.convergence = clamp(this.convergence, 0.0, 1.0);
		if (Double.isNaN(this.windVariation)) this.windVariation = 0.75;
		if (Double.isNaN(this.convergence)) this.convergence = 0.7;
		if (this.configVersion < 2) {
			// Version 2 shrank the wind's full scale so space never folds; the old defaults
			// map to the new ones, which give the same sky.
			if (this.windVariation == 0.5) this.windVariation = 0.75;
			if (this.convergence == 0.4) this.convergence = 0.7;
			this.configVersion = 2;
		}
		if (this.configVersion < 3) {
			// Version 3 raised the default height; files still on the old default move with it.
			if (this.heightOffset == 0) this.heightOffset = 64;
			this.configVersion = 3;
		}
		this.stormFrequency = clamp(this.stormFrequency, 0.0, 1.0);
		this.midClouds = Double.isNaN(this.midClouds) ? 0.3 : clamp(this.midClouds, 0.0, 1.0);
		this.highClouds = Double.isNaN(this.highClouds) ? 0.4 : clamp(this.highClouds, 0.0, 1.0);
		this.dryBiomes = Double.isNaN(this.dryBiomes) ? 0.85 : clamp(this.dryBiomes, 0.0, 1.0);
		this.maxDistance = clamp(this.maxDistance, 256, 4096);
		this.farDistance = this.farDistance <= 0 ? 0 : clamp(this.farDistance, 1024, 16384);
		this.opacity = clamp(this.opacity, 0.2, 1.0);
		if (Double.isNaN(this.coverage)) this.coverage = 0.5;
		if (Double.isNaN(this.windSpeed)) this.windSpeed = 1.2;
		if (Double.isNaN(this.windDirection)) this.windDirection = 20.0;
		if (Double.isNaN(this.evolutionSpeed)) this.evolutionSpeed = 1.0;
		if (Double.isNaN(this.stormFrequency)) this.stormFrequency = 0.35;
		if (Double.isNaN(this.opacity)) this.opacity = 1.0;
		this.fogIntensity = Double.isNaN(this.fogIntensity) ? 1.0 : clamp(this.fogIntensity, 0.0, 2.0);
	}

	private static int clamp(int v, int min, int max) {
		return Math.max(min, Math.min(max, v));
	}

	private static double clamp(double v, double min, double max) {
		return Math.max(min, Math.min(max, v));
	}
}
