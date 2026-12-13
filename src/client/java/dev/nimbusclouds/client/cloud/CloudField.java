package dev.nimbusclouds.client.cloud;

import dev.nimbusclouds.client.climate.Aridity;
import dev.nimbusclouds.client.terrain.TerrainContext;
import dev.nimbusclouds.client.terrain.TerrainGrid;

/**
 * The cloud density model. For a column of voxels it answers which layers are filled
 * (one bit per layer) and how stormy the column is. Thread-safe: it has no mutable state.
 *
 * <p>A fractal 2D field gives each spot a cloud "strength". Strength sets how tall the cloud
 * grows (cumulus towers with a flat base) and a 3D detail noise, which changes with height,
 * pushes the sides in and out and breaks the tops into cauliflower-like bulges. The required
 * strength rises with height, so every tower ends in a rounded dome. A second, very large-scale
 * field forms storm cells that grow into tall, dark towers.
 */
public final class CloudField {
	/** Size of the scratch array {@link #column} needs. */
	public static final int SCRATCH = 11;

	/** Height of the strongest normal cloud, in multiples of the configured thickness. */
	public static final double MAX_HEIGHT_FACTOR = 2.2;
	/**
	 * Clouds whose top is above this many times the configured thickness rain in fair weather (showers
	 * under the tallest towers). Set so that showers are as common as before the heights varied.
	 */
	public static final double SHOWER_TOP_FACTOR = 1.4;
	/** Height share left to a cloud where the air is calmest (see {@link #lift}). */
	private static final double LIFT_MIN = 0.32;
	/** Strength a low cloud loses over fully dry land: enough to leave only the odd small cumulus. */
	private static final double DRY_STRENGTH = 1.1;

	private final CloudShape shape;
	private final GradientNoise coverageNoise;
	private final GradientNoise detailNoise;
	private final GradientNoise stormNoise;
	private final Aridity aridity;
	/**
	 * The giant storms already worked out, by grid cell: every column asks for the nine cells around
	 * it, and neighbouring columns ask for the same ones. Entries are immutable, so threads may share
	 * them without locking (a lost write only means working one out again).
	 */
	private final GiantEntry[] giants = new GiantEntry[GIANT_CACHE];
	private static final int GIANT_CACHE = 256;

	private record GiantEntry(int i, int j, double t, Giant giant) {
	}

	/** The fractal noises of this field at its shape's time, one set per thread (see GradientNoise.Fbm). */
	private final ThreadLocal<Fractals> fractals = ThreadLocal.withInitial(Fractals::new);

	private final class Fractals {
		final double t = CloudField.this.shape.time();
		final GradientNoise.Fbm macro = CloudField.this.coverageNoise.fbm(this.t * 0.15, 2);
		final GradientNoise.Fbm coverage = CloudField.this.coverageNoise.fbm(this.t, 4);
		final GradientNoise.Fbm storm = CloudField.this.stormNoise.fbm(this.t * 0.4, 2);
		final GradientNoise.Fbm vigor = CloudField.this.detailNoise.fbm(this.t * 0.7, 2);
		final GradientNoise.Fbm patch = CloudField.this.coverageNoise.fbm(this.t * 0.5, 3);
		final GradientNoise.Fbm cirrusRegion = CloudField.this.stormNoise.fbm(this.t * 0.3, 2);
		final GradientNoise.Fbm streak = CloudField.this.coverageNoise.fbm(this.t, 3);
		final GradientNoise.Fbm strataRegion = CloudField.this.stormNoise.fbm(this.t * 0.15, 2);
	}

	public CloudField(CloudShape shape) {
		this(shape, null);
	}

	/**
	 * @param aridity dry land under the clouds (they thin out over it), or null to ignore it
	 */
	public CloudField(CloudShape shape, Aridity aridity) {
		this.shape = shape;
		this.aridity = aridity;
		this.coverageNoise = new GradientNoise(shape.seed());
		this.detailNoise = new GradientNoise(shape.seed() * 31L + 7L);
		this.stormNoise = new GradientNoise(shape.seed() * 131L + 17L);
	}

	public CloudShape shape() {
		return this.shape;
	}

	/** How much dry land below weakens the clouds at this cloud-space position, 0..1. */
	private double dryness(double cloudX, double cloudZ) {
		return this.aridity == null ? 0.0 : this.aridity.at(cloudX, cloudZ);
	}

	private static double smoothstep(double edge0, double edge1, double x) {
		double t = Math.max(0.0, Math.min(1.0, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0 - 2.0 * t);
	}

	private double detail(double x, double y, double z) {
		GradientNoise n = this.detailNoise;
		return n.noise3(x, y, z) * 0.62 + n.noise3(x * 2.1, y * 2.1, z * 2.1) * 0.27 + n.noise3(x * 4.3, y * 4.3, z * 4.3) * 0.11;
	}

	/**
	 * @param cellX    cloud-space column X, in cells
	 * @param cellZ    cloud-space column Z, in cells
	 * @param stormOut receives how stormy the column is, 0..{@link CloudMesher#STORM_FINE}, at {@code index}; may be null
	 * @return bit {@code y} is set when layer {@code y} is filled
	 */
	public long column(int cellX, int cellZ, byte[] stormOut, int index) {
		return this.column(cellX, cellZ, stormOut, index, null, 0, 0, null, null);
	}

	/**
	 * Same as {@link #column(int, int, byte[], int)}, with local wind: the column is looked up where
	 * the wind has carried it from, and grows where the air converges (that is what merges clouds).
	 *
	 * @param flow    wind around the mesh, or null for the uniform wind only
	 * @param centerX the cell the flow grid is centred on
	 * @param terrain terrain the clouds react to (climb hills, form caps, part around peaks), or null
	 * @param scratch at least {@link #SCRATCH} doubles, reused to avoid allocation; may be null when flow and terrain are null
	 */
	public long column(
		int cellX, int cellZ, byte[] stormOut, int index, FlowGrid flow, int centerX, int centerZ, TerrainContext terrain, double[] scratch
	) {
		CloudShape s = this.shape;
		double cloudX = (cellX + 0.5) * s.cellWidth();
		double cloudZ = (cellZ + 0.5) * s.cellWidth();
		double bx = cloudX;
		double bz = cloudZ;
		double t = s.time();
		double compression = 0.0;
		double flowX = 0.0;
		double flowZ = 0.0;
		if (flow != null) {
			flow.sample(cellX - centerX + 0.5, cellZ - centerZ + 0.5, scratch);
			bx -= scratch[0];
			bz -= scratch[1];
			flowX = scratch[2];
			flowZ = scratch[3];
			compression = Math.max(-0.35, Math.min(0.35, scratch[4] - 1.0));
		}

		// A giant storm is cut by the terrain it drifts over, like the low clouds.
		if (s.kind() == CloudKind.CUMULONIMBUS && terrain != null) {
			if (stormOut != null) {
				stormOut[index] = 0;
			}

			long giant = this.giantColumn(bx, bz, t);
			if (giant == 0L) {
				return 0L;
			}

			terrain.sweep(cloudX + terrain.windOffsetX(), cloudZ + terrain.windOffsetZ(), flowX, flowZ, scratch, 8);
			return this.fitOverTerrain(
				terrain, giant, scratch[8] + 3.0 * this.stormNoise.noise2((cloudX + terrain.windOffsetX()) / 9.0, (cloudZ + terrain.windOffsetZ()) / 9.0), TerrainGrid.UNKNOWN
			);
		}

		if (s.kind() != CloudKind.CUMULUS) {
			if (stormOut != null) {
				stormOut[index] = 0;
			}

			return switch (s.kind()) {
				case ALTOCUMULUS -> this.altocumulus(bx, bz, t, compression, this.dryness(cloudX, cloudZ));
				case CIRRUS -> this.cirrus(bx, bz, t);
				case CUMULONIMBUS -> this.giantColumn(bx, bz, t);
				default -> this.stratospheric(bx, bz, t);
			};
		}

		// A giant cumulonimbus stands here: its own (taller-voxel) mesh draws it, not this one.
		if (s.giantStorms() > 0.0 && this.underGiant(bx, bz, t)) {
			if (stormOut != null) {
				stormOut[index] = 0;
			}

			return 0L;
		}

		// Terrain is fixed in the world while the clouds drift: look it up where this column is right now.
		double ground = TerrainGrid.UNKNOWN;
		double hills = TerrainGrid.UNKNOWN;
		double massif = TerrainGrid.UNKNOWN;
		double ring = 0.0;
		double nearPeak = 0.0;
		if (terrain != null) {
			double worldX = cloudX + terrain.windOffsetX();
			double worldZ = cloudZ + terrain.windOffsetZ();
			// The mesh drifts with the wind until the next one: keep clear of everything along the way.
			terrain.sweep(worldX, worldZ, flowX, flowZ, scratch, 8);
			if (terrain.obstacles() != null) {
				terrain.obstacles().sample(worldX, worldZ, scratch, 5);
				double distance = Math.min(scratch[5], scratch[10]);
				// The massif is smooth and coarse: a ragged edge keeps the opening from looking drawn.
				double edge = TerrainContext.CLEARANCE + 10.0 * (1.0 + this.stormNoise.noise2(worldX / 22.0, worldZ / 22.0));
				if (distance < edge) {
					if (stormOut != null) {
						stormOut[index] = 0;
					}

					return 0L;
				}

				nearPeak = 1.0 - smoothstep(edge, edge + 28.0, distance);
				if (distance < TerrainContext.PART_WIDTH) {
					// Part around the peak: near it, use the cloud that would have been over the peak,
					// so clouds squeeze into a ring instead of vanishing (they open in front, close behind).
					ring = 1.0 - distance / TerrainContext.PART_WIDTH;
					ring *= ring;
					bx -= scratch[6] * TerrainContext.PART_PUSH * ring;
					bz -= scratch[7] * TerrainContext.PART_PUSH * ring;
				}
			}

			// Small things (trees, buildings) only carve; a ragged clearance hides the 4-block cells.
			ground = scratch[8] + 3.0 * this.stormNoise.noise2(worldX / 9.0, worldZ / 9.0);
			hills = scratch[9];
			massif = terrain.grid().massifHeight(worldX, worldZ);
		}

		Fractals fractals = this.fractals.get();
		double macro = fractals.macro.at(bx / 3000.0 + 311.7, bz / 3000.0 - 73.3);
		double n = fractals.coverage.at(bx / 270.0, bz / 270.0);
		double n01 = Math.max(0.0, Math.min(1.0, 0.5 + n * 0.95));
		double threshold = Math.max(0.0, Math.min(1.0, 1.0 - s.coverage() - macro * 0.25));
		double strength = (n01 - threshold) / Math.max(1.0 - threshold, 0.4);

		// Over dry land the air is too dry for clouds: they thin out and storms die down.
		double dry = this.dryness(cloudX, cloudZ);
		double storm = 0.0;
		if (s.stormThreshold() < 1.0) {
			double sn = fractals.storm.at(bx / 3200.0 + 91.3, bz / 3200.0 - 47.1);
			storm = smoothstep(s.stormThreshold(), s.stormThreshold() + 0.07, 0.5 + sn * 0.95) * (1.0 - dry);
			if (storm > 0.0) {
				strength = Math.max(strength, storm * (0.6 + 0.4 * n01));
			}
		}

		strength += s.convergence() * 2.5 * compression - DRY_STRENGTH * dry;
		if (terrain != null) {
			// Squeezed air around a peak makes a denser rim; big hills just below the base grow cloud caps.
			// Only the massif counts: a building must not grow a tower of cloud over itself.
			strength += 0.25 * ring - 0.7 * nearPeak;
			strength += 0.3 * smoothstep(terrain.baseY() - 56.0, terrain.baseY() - 6.0, massif);
		}

		if (stormOut != null) {
			stormOut[index] = (byte) Math.round(storm * CloudMesher.STORM_FINE);
		}

		// Detail can push a cloud's side out by about this much strength, so weaker spots are empty.
		if (strength < -0.3) {
			return 0L;
		}

		double positive = Math.max(0.0, strength);
		double maxHeight = s.thickness() * (0.25 + (MAX_HEIGHT_FACTOR - 0.25) * Math.pow(Math.min(1.0, positive), 0.45) * this.lift(bx, bz, storm, fractals))
			* (1.0 + storm * (CloudShape.STORM_TOWER_FACTOR - 1.0));
		int h = s.cellHeight();
		double dx = bx / 52.0;
		double dz = bz / 52.0;
		// The detail noise of this column, octave by octave (see detail()).
		GradientNoise.Line octave1 = this.detailNoise.line().at(dx, dz);
		GradientNoise.Line octave2 = this.detailNoise.line().at(dx * 2.1, dz * 2.1);
		GradientNoise.Line octave3 = this.detailNoise.line().at(dx * 4.3, dz * 4.3);
		long mask = 0L;
		for (int y = 0; y < s.layers(); y++) {
			double yb = (y + 0.5) * h;
			if (yb > maxHeight * 1.3) {
				break;
			}

			double dy = yb / 44.0 - t * 2.0;
			double d = octave1.noise(dy) * 0.62 + octave2.noise(dy * 2.1) * 0.27 + octave3.noise(dy * 4.3) * 0.11;
			double rel = yb / maxHeight;
			// Strength left after the dome shaping: positive means inside the cloud.
			double edge = strength + 0.32 * d - 0.45 * rel * rel;
			if (edge > 0.0 && rel < 1.0 + 0.3 * d) {
				// Thin wisps at the very edge float one voxel up instead of touching the flat base.
				if (y == 0 && edge < 0.06) {
					continue;
				}

				mask |= 1L << y;
			}
		}

		if (terrain != null && mask != 0L) {
			mask = this.fitOverTerrain(terrain, mask, ground, hills);
		}

		return mask;
	}

	/**
	 * How high the air here lets a cloud climb, 0..1, apart from how much cloud there is: the air's
	 * instability varies from place to place, so clouds of the same size grow to different heights and
	 * a big mass rises in separate turrets instead of a flat plateau. Most stay low and flat (humilis),
	 * fewer grow (mediocris), a few tower (congestus). Storms always climb.
	 */
	private double lift(double bx, double bz, double storm, Fractals fractals) {
		double v = Math.max(0.0, Math.min(1.0, 0.5 + 1.9 * fractals.vigor.at(bx / 170.0 + 57.1, bz / 170.0 - 19.7)));
		double lift = LIFT_MIN + (1.0 - LIFT_MIN) * v;
		return lift + (1.0 - lift) * storm;
	}

	/**
	 * Mid-level sheet: patches of small rounded puffs in rows ("mackerel sky"). With more coverage
	 * (rain) the puffs fill in and the patches join into a grey altostratus sheet.
	 */
	private long altocumulus(double bx, double bz, double t, double compression, double dry) {
		CloudShape s = this.shape;
		double patch = this.fractals.get().patch.at(bx / 1400.0, bz / 1400.0);
		// Patchy sheets: at 30% coverage roughly half the sky holds a field of puffs (fewer over dry land).
		double sheet = (patch * 1.4 + s.coverage() - 0.3) * 2.5 + compression * s.convergence() - 2.0 * dry;
		if (sheet <= 0.0) {
			return 0L;
		}

		// Puffs a couple of voxels wide, lined up in loose rows across the wind.
		double along = bx * Math.cos(s.windAngle()) + bz * Math.sin(s.windAngle());
		double across = -bx * Math.sin(s.windAngle()) + bz * Math.cos(s.windAngle());
		double puff = this.detailNoise.noise3(along / 26.0, t * 3.0, across / 40.0) + 0.35 * Math.sin(along / 21.0 + across / 300.0);
		double strength = puff * 0.9 + Math.min(1.0, sheet) * 1.1 + s.coverage() * 0.3 - 0.6;
		long mask = 0L;
		for (int y = 0; y < s.layers(); y++) {
			if (strength > 0.25 + 0.35 * y + 0.2 * Math.abs(y - 1)) {
				mask |= 1L << y;
			}
		}

		return mask;
	}

	/** High cirrus: long thin streaks lined up with the wind, with hooked ends. */
	private long cirrus(double bx, double bz, double t) {
		CloudShape s = this.shape;
		double along = bx * Math.cos(s.windAngle()) + bz * Math.sin(s.windAngle());
		double across = -bx * Math.sin(s.windAngle()) + bz * Math.cos(s.windAngle());
		Fractals fractals = this.fractals.get();
		double region = fractals.cirrusRegion.at(bx / 2600.0, bz / 2600.0);
		double streak = fractals.streak.at(along / 760.0, across / 48.0);
		double hook = this.detailNoise.noise2(along / 140.0, across / 30.0) * 0.25;
		double value = 0.5 + streak * 0.95 + hook + region * 0.45;
		return value > 1.0 - s.coverage() * 0.75 ? 1L : 0L;
	}

	/**
	 * Polar stratospheric (nacreous) clouds: rare, very high, thin wavy bands across the wind,
	 * standing over a few regions of the sky. Their colours are added in the shader.
	 */
	private long stratospheric(double bx, double bz, double t) {
		CloudShape s = this.shape;
		double region = this.fractals.get().strataRegion.at(bx / 5200.0 + 17.0, bz / 5200.0 - 5.0);
		double presence = (region - 0.2) * 3.0 * s.coverage();
		if (presence <= 0.0) {
			return 0L;
		}

		double along = bx * Math.cos(s.windAngle()) + bz * Math.sin(s.windAngle());
		double bend = 2.5 * this.coverageNoise.noise2(bx / 700.0, bz / 700.0);
		double wave = Math.sin(along / 150.0 + bend);
		double grain = this.detailNoise.noise2(bx / 90.0, bz / 90.0) * 0.35;
		return Math.min(1.0, presence) * 0.9 + wave * 0.45 + grain - 0.55 > 0.0 ? 1L : 0L;
	}

	/** At most one giant cumulonimbus per cell of this grid, in blocks of cloud space. */
	public static final double GIANT_SPACING = 4500.0;
	/** A giant storm grows, matures, rains out and leaves its anvil over this many seconds. */
	private static final double GIANT_LIFE_SECONDS = 2400.0;
	/** Share of its life a storm exists; the rest of the time its grid cell stays empty. */
	private static final double GIANT_ACTIVE = 0.72;

	/** What the top of a grown giant cumulonimbus looks like. */
	public enum Species {
		/** Rounded cauliflower top and no anvil: a storm that stops short of the tropopause. */
		CALVUS,
		/** Ragged, fibrous top drawn out by the high wind into streaks, with no flat anvil. */
		CAPILLATUS,
		/** A flat-topped anvil spreading out downwind. */
		INCUS
	}

	/**
	 * Debugging aid for tests: when 0..2, every giant storm is of that species; 3 makes every one a
	 * supercell. Features are then all on as well. -1 (the default) leaves them to chance.
	 */
	public static volatile int debugForm = -1;

	/**
	 * One giant cumulonimbus as it is now.
	 *
	 * @param x         centre of its base, cloud space
	 * @param height    current height of the top above the cloud base, in blocks
	 * @param tower     radius of the tower at its base
	 * @param anvil     radius of the full anvil (or fibrous top)
	 * @param growth    0..1, how far it has grown
	 * @param anvilOn   0..1, how far the anvil has spread
	 * @param decay     0..1, how far the tower has rained out (the anvil lingers)
	 * @param species   the shape of its top once grown
	 * @param supercell a rotating storm: wider, banded tower and a bigger anvil
	 * @param overshoot 0..1, dome pushed up through the anvil by the updraught
	 * @param mammatus  0..1, pouches hanging under the anvil
	 * @param arcus     0..1, shelf cloud along the gust front ahead of the storm
	 * @param pileus    0..1, thin smooth cap over the rising top
	 */
	public record Giant(
		double x, double z, double height, double tower, double anvil, double growth, double anvilOn, double decay,
		Species species, boolean supercell, double overshoot, double mammatus, double arcus, double pileus
	) {
	}

	private static long mixBits(long h) {
		h = (h ^ (h >>> 33)) * 0xFF51AFD7ED558CCDL;
		h = (h ^ (h >>> 33)) * 0xC4CEB9FE1A85EC53L;
		return h ^ (h >>> 33);
	}

	private static double unit(long h, int k) {
		return (mixBits(h + k * 0x9E3779B97F4A7C15L) >>> 11) * 0x1.0p-53;
	}

	/** The giant storm of grid cell (i, j) at noise time t, or null when there is none right now. */
	public Giant giant(int i, int j, double t) {
		int slot = (i * 31 + j) & (GIANT_CACHE - 1);
		GiantEntry entry = this.giants[slot];
		if (entry != null && entry.i() == i && entry.j() == j && entry.t() == t) {
			return entry.giant();
		}

		Giant giant = this.computeGiant(i, j, t);
		this.giants[slot] = new GiantEntry(i, j, t, giant);
		return giant;
	}

	private static final Species[] SPECIES = Species.values();

	private Giant computeGiant(int i, int j, double t) {
		CloudShape s = this.shape;
		long h = mixBits(s.seed() * 31L + i * 0x632BE59BD9B4E019L + j * 0x85157AF5L);
		if (unit(h, 0) >= s.giantStorms()) {
			return null;
		}

		// Noise time runs at 1/600 of the evolution-scaled seconds.
		double life = t * 600.0 / GIANT_LIFE_SECONDS + unit(h, 1);
		double phase = life - Math.floor(life);
		if (phase >= GIANT_ACTIVE) {
			return null;
		}

		// Each storm draws its own form: some stop short of the tropopause, a few rotate.
		int form = debugForm;
		boolean forced = form >= 0;
		if (!forced) {
			double roll = unit(h, 7);
			form = roll < 0.07 ? 3 : roll < 0.35 ? 0 : roll < 0.6 ? 1 : 2;
		}

		boolean supercell = form == 3;
		Species species = supercell ? Species.INCUS : SPECIES[form];
		double x = (i + 0.2 + 0.6 * unit(h, 4)) * GIANT_SPACING;
		double z = (j + 0.2 + 0.6 * unit(h, 5)) * GIANT_SPACING;
		// Over dry land a storm cannot feed: it shrinks and rains out, and grows back if it drifts off it.
		double starve = smoothstep(0.15, 0.85, this.dryness(x, z));
		if (starve > 0.999) {
			return null;
		}

		double growth = smoothstep(0.0, 0.22, phase) * (1.0 - starve);
		double decay = Math.max(smoothstep(0.5, GIANT_ACTIVE, phase), starve);
		double tower = (170.0 + 150.0 * unit(h, 2)) * (supercell ? 1.3 : species == Species.CALVUS ? 0.85 : 1.0);
		// Grown storms reach the tropopause (the cirrus level) and spread out there; calvus stop below it.
		double top = CloudKind.CIRRUS.altitude + 30.0 + 50.0 * unit(h, 3);
		if (species == Species.CALVUS) {
			top *= 0.55 + 0.2 * unit(h, 8);
		} else if (supercell) {
			top += 30.0;
		}

		double spread = (2.3 + 1.1 * unit(h, 6)) * (supercell ? 1.2 : species == Species.CAPILLATUS ? 0.75 : 1.0);
		double anvilOn = species == Species.CALVUS ? 0.0 : smoothstep(0.55, 1.0, growth);
		// The updraught pushes a dome through the anvil only while it is strong.
		double overshoot = species == Species.CALVUS ? 0.0
			: (forced || supercell ? 1.0 : unit(h, 9) < 0.5 ? 0.5 + 0.5 * unit(h, 10) : 0.0) * (1.0 - decay);
		// Pouches sag under a mature anvil, most of all as the storm dies.
		double mammatus = species == Species.CALVUS || !(forced || supercell || unit(h, 11) < 0.45) ? 0.0
			: anvilOn * (forced ? 1.0 : smoothstep(0.3, 0.55, phase));
		// The gust front of the rain-cooled outflow lifts a shelf cloud ahead of a mature storm.
		double arcus = forced || supercell || unit(h, 12) < 0.35
			? (forced ? 1.0 : smoothstep(0.15, 0.3, phase)) * (1.0 - decay) : 0.0;
		// A cap forms over the top while it shoots up through moist air, and is swallowed after.
		double pileus = forced ? 1.0 - decay
			: unit(h, 13) < 0.45 ? smoothstep(0.03, 0.07, phase) * (1.0 - smoothstep(0.15, 0.21, phase)) : 0.0;
		return new Giant(
			x,
			z,
			top * (0.22 + 0.78 * growth),
			tower,
			tower * spread,
			growth,
			anvilOn,
			decay,
			species,
			supercell,
			overshoot,
			mammatus,
			arcus,
			pileus
		);
	}

	/** Whether the tower of a giant storm stands at this column (the low clouds leave room for it). */
	private boolean underGiant(double bx, double bz, double t) {
		int ci = (int) Math.floor(bx / GIANT_SPACING);
		int cj = (int) Math.floor(bz / GIANT_SPACING);
		for (int dj = -1; dj <= 1; dj++) {
			for (int di = -1; di <= 1; di++) {
				Giant g = this.giant(ci + di, cj + dj, t);
				if (g != null) {
					double dx = bx - g.x();
					double dz = bz - g.z();
					double r = this.giantBaseRadius(g) * 1.1;
					if (g.decay() < 0.8 && dx * dx + dz * dz < r * r || this.arcusTop(g, dx, dz) > 0.0) {
						return true;
					}
				}
			}
		}

		return false;
	}

	private double giantBaseRadius(Giant g) {
		return g.tower() * 1.15 * (1.0 - g.decay()) + 0.25 * g.tower();
	}

	/**
	 * Height of the shelf cloud above the cloud base at this offset from the storm centre, 0 where
	 * there is none: a wedge along the leading edge, highest where it meets the storm.
	 */
	private double arcusTop(Giant g, double dx, double dz) {
		if (g.arcus() <= 0.0) {
			return 0.0;
		}

		double d = Math.hypot(dx, dz);
		// From the foot of the tower outwards.
		double inner = g.tower() * 1.05 * (1.0 - g.decay());
		double width = g.tower() * (g.supercell() ? 1.2 : 0.85);
		if (d < inner || d > inner + width) {
			return 0.0;
		}

		// The storm moves with the wind: the gust front bulges out ahead of it.
		CloudShape s = this.shape;
		double ahead = (dx * Math.cos(s.windAngle()) + dz * Math.sin(s.windAngle())) / d;
		double arc = smoothstep(0.3, 0.75, ahead);
		double outward = (d - inner) / width;
		return g.arcus() * arc * Math.sqrt(1.0 - outward) * (g.supercell() ? 120.0 : 85.0);
	}

	/** The layers a giant cumulonimbus fills at this column (union of the storms near it). */
	private long giantColumn(double bx, double bz, double t) {
		int ci = (int) Math.floor(bx / GIANT_SPACING);
		int cj = (int) Math.floor(bz / GIANT_SPACING);
		long mask = 0L;
		for (int dj = -1; dj <= 1; dj++) {
			for (int di = -1; di <= 1; di++) {
				Giant g = this.giant(ci + di, cj + dj, t);
				if (g != null) {
					mask |= this.giantMask(g, bx, bz, t);
				}
			}
		}

		return mask;
	}

	/**
	 * A tower with cauliflower bulges that narrows a little with height and a rounded top. Grown
	 * storms spread out under the tropopause: a flat-topped anvil drifting downwind (incus) or a
	 * ragged fibrous top (capillatus). Some have an overshooting dome, pouches under the anvil
	 * (mammatus), a shelf cloud ahead (arcus) or a thin cap over the rising top (pileus); supercells
	 * have a banded, corkscrewing tower. As the storm rains out the tower thins away first.
	 */
	private long giantMask(Giant g, double bx, double bz, double t) {
		CloudShape s = this.shape;
		double dx = bx - g.x();
		double dz = bz - g.z();
		double reach = g.anvil() * 1.9;
		if (dx * dx + dz * dz > reach * reach) {
			return 0L;
		}

		// A ragged outline instead of a circle.
		double warp = 0.24 * g.tower();
		double wx = dx + warp * this.stormNoise.noise2(bx / 330.0 + 11.3, bz / 330.0);
		double wz = dz + warp * this.stormNoise.noise2(bx / 330.0, bz / 330.0 - 7.9);
		double ca = Math.cos(s.windAngle());
		double sa = Math.sin(s.windAngle());
		double centre = Math.hypot(wx, wz);
		boolean fibrous = g.species() == Species.CAPILLATUS;
		double height = g.height();
		if (fibrous) {
			// No lid: the top rises and falls in tufts.
			height *= 1.0 + 0.07 * this.stormNoise.noise2(bx / 260.0 - 3.1, bz / 260.0 + 8.7);
		}

		double along = bx * ca + bz * sa;
		double across = bz * ca - bx * sa;
		double dome = 1.0 + 0.06 + 0.07 * g.overshoot();
		double twist = Math.atan2(wz, wx);
		int ch = s.cellHeight();
		long mask = 0L;
		for (int y = 0; y < s.layers(); y++) {
			double yb = (y + 0.5) * ch;
			double hf = yb / height;
			if (hf > dome) {
				break;
			}

			// The anvil is a layer of fixed depth under the top, however tall the tower has grown.
			double anvil = smoothstep(height - 220.0, height - 80.0, yb) * g.anvilOn();
			double shift = (g.anvil() - g.tower()) * 0.55 * anvil;
			double r = Math.hypot(wx - ca * shift, wz - sa * shift);
			// A wider skirt at the base, a slight narrowing upwards, thinning as the storm rains out.
			double tower = g.tower() * (1.0 - 0.12 * hf) * (1.0 + 0.18 * (1.0 - smoothstep(0.0, 0.1, hf))) * (1.0 - g.decay());
			if (g.supercell()) {
				// Banded, corkscrewing flanks of a rotating updraught.
				tower *= 1.0 + 0.11 * Math.sin(yb / 30.0 - twist);
			}

			if (hf > 0.62) {
				// Rounded top, until the anvil spreads out over it.
				double over = Math.min(1.0, (hf - 0.62) / 0.38);
				tower *= Math.sqrt(Math.max(0.0, 1.0 - over * over));
			}

			// The anvil spreads out fast at its base: a shelf overhanging the tower, not a cone.
			double radius = tower + (g.anvil() * (1.0 - 0.35 * g.decay()) - tower) * Math.sqrt(anvil);
			if (hf > 1.0) {
				// Flat anvil top; only the overshooting dome rises above it.
				double over = (hf - 1.0) / (dome - 1.0);
				radius = g.overshoot() <= 0.0 ? 0.0
					: (0.3 + 0.2 * g.overshoot()) * g.tower() * (1.0 - g.decay()) * Math.sqrt(Math.max(0.0, 1.0 - over * over));
				r = centre;
			}

			if (radius <= 0.0) {
				continue;
			}

			double d = this.detailNoise.noise3(bx / 150.0, yb / 110.0 - t * 3.0, bz / 150.0) * 0.6
				+ this.detailNoise.noise3(bx / 56.0, yb / 48.0, bz / 56.0) * 0.4;
			// Cauliflower bulges on the tower; the anvil is smooth with a fibrous rim; supercells are smoother.
			double bump = (g.supercell() ? 0.2 : 0.34) - 0.26 * anvil;
			if (fibrous && anvil > 0.0) {
				// Streaks drawn out along the high wind, with gaps between them.
				double fibre = this.detailNoise.noise3(along / 300.0, yb / 40.0, across / 42.0);
				if (fibre < -0.3 * anvil) {
					continue;
				}

				bump += 0.45 * anvil;
				d = 0.5 * d + 0.5 * fibre;
			}

			if (r < radius * (1.0 + bump * d)) {
				mask |= 1L << y;
			}
		}

		if (g.mammatus() > 0.0 && mask != 0L) {
			double shift = (g.anvil() - g.tower()) * 0.55 * g.anvilOn();
			mask |= this.mammatus(g, mask, centre, Math.hypot(wx - ca * shift, wz - sa * shift), bx, bz, ch);
		}

		if (g.arcus() > 0.0) {
			double shelf = this.arcusTop(g, dx, dz) * (1.0 + 0.25 * this.stormNoise.noise2(bx / 60.0, bz / 60.0));
			int layers = (int) Math.round(shelf / ch);
			if (layers > 0) {
				mask |= (1L << Math.min(layers, 62)) - 1L;
			}
		}

		if (g.pileus() > 0.0) {
			// A thin smooth hood arched over the top, wider than the top it caps.
			double cap = 0.8 * g.tower() * Math.sqrt(g.pileus()) * (1.0 + 0.12 * this.stormNoise.noise2(bx / 90.0, bz / 90.0));
			if (centre < cap) {
				double q = centre / cap;
				double top = g.height() * (g.overshoot() > 0.0 ? dome : 1.0) + 30.0 - 50.0 * q * q;
				int y = (int) Math.floor(top / ch);
				if (y >= 0 && y < s.layers()) {
					mask |= 1L << y;
				}
			}
		}

		return mask;
	}

	/** Round pouches hanging from the underside of the anvil, away from the tower. */
	private long mammatus(Giant g, long mask, double centre, double fromAnvil, double bx, double bz, int ch) {
		int lowest = Long.numberOfTrailingZeros(mask);
		double underside = (lowest + 0.5) * ch;
		if (underside < g.height() * 0.55 || centre < g.tower() * (1.0 - g.decay()) * 1.1) {
			return 0L;
		}

		// A field of lobes about 160 blocks across, jostled so they do not line up.
		double jx = 1.3 * this.stormNoise.noise2(bx / 400.0 + 5.5, bz / 400.0);
		double jz = 1.3 * this.stormNoise.noise2(bx / 400.0, bz / 400.0 + 2.2);
		double lobe = 0.5 + 0.5 * Math.sin(bx / 50.0 + jx) * Math.sin(bz / 50.0 + jz);
		double rim = 1.0 - smoothstep(0.7, 1.0, fromAnvil / g.anvil());
		double sag = g.mammatus() * rim * 96.0 * Math.sqrt(smoothstep(0.3, 1.0, lobe));
		int layers = Math.min(lowest, (int) Math.round(sag / ch));
		if (layers <= 0) {
			return 0L;
		}

		return ((1L << lowest) - 1L) & ~((1L << (lowest - layers)) - 1L);
	}

	/** Lifts the cloud deck over hills and cuts away anything still too close to the ground. */
	private long fitOverTerrain(TerrainContext terrain, long mask, double ground, double hills) {
		CloudShape s = this.shape;
		int h = s.cellHeight();
		long allLayers = (1L << s.layers()) - 1L;
		double climb = hills + TerrainContext.CLEARANCE - terrain.baseY();
		if (climb > 0.0) {
			int lift = (int) Math.round(Math.min(terrain.maxLift(), climb) / h);
			mask = lift >= 63 ? 0L : (mask << lift) & allLayers;
		}

		double above = ground + TerrainContext.CLEARANCE - terrain.baseY();
		if (above > 0.0) {
			int lowest = (int) Math.ceil(above / h);
			mask = lowest >= 63 ? 0L : mask & ~((1L << lowest) - 1L);
		}

		return mask;
	}
}
