package dev.nimbusclouds.client.cloud;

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
	/** Height of the strongest normal cloud, in multiples of the configured thickness. */
	public static final double MAX_HEIGHT_FACTOR = 1.85;

	private final CloudShape shape;
	private final GradientNoise coverageNoise;
	private final GradientNoise detailNoise;
	private final GradientNoise stormNoise;

	public CloudField(CloudShape shape) {
		this.shape = shape;
		this.coverageNoise = new GradientNoise(shape.seed());
		this.detailNoise = new GradientNoise(shape.seed() * 31L + 7L);
		this.stormNoise = new GradientNoise(shape.seed() * 131L + 17L);
	}

	public CloudShape shape() {
		return this.shape;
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
	 * @param stormOut receives the column's storm level, 0..3, at {@code index}; may be null
	 * @return bit {@code y} is set when layer {@code y} is filled
	 */
	public long column(int cellX, int cellZ, byte[] stormOut, int index) {
		return this.column(cellX, cellZ, stormOut, index, null, 0, 0, null);
	}

	/**
	 * Same as {@link #column(int, int, byte[], int)}, with local wind: the column is looked up where
	 * the wind has carried it from, and grows where the air converges (that is what merges clouds).
	 *
	 * @param flow    wind around the mesh, or null for the uniform wind only
	 * @param centerX the cell the flow grid is centred on
	 * @param scratch at least 5 doubles, reused to avoid allocation; may be null when flow is null
	 */
	public long column(int cellX, int cellZ, byte[] stormOut, int index, FlowGrid flow, int centerX, int centerZ, double[] scratch) {
		CloudShape s = this.shape;
		double bx = (cellX + 0.5) * s.cellWidth();
		double bz = (cellZ + 0.5) * s.cellWidth();
		double t = s.time();
		double compression = 0.0;
		if (flow != null) {
			flow.sample(cellX - centerX + 0.5, cellZ - centerZ + 0.5, scratch);
			bx -= scratch[0];
			bz -= scratch[1];
			compression = Math.max(-0.35, Math.min(0.35, scratch[4] - 1.0));
		}

		double macro = this.coverageNoise.fbm2(bx / 3000.0 + 311.7, bz / 3000.0 - 73.3, t * 0.15, 2);
		double n = this.coverageNoise.fbm2(bx / 270.0, bz / 270.0, t, 4);
		double n01 = Math.max(0.0, Math.min(1.0, 0.5 + n * 0.95));
		double threshold = Math.max(0.0, Math.min(1.0, 1.0 - s.coverage() - macro * 0.25));
		double strength = (n01 - threshold) / Math.max(1.0 - threshold, 0.08);

		double storm = 0.0;
		if (s.stormThreshold() < 1.0) {
			double sn = this.stormNoise.fbm2(bx / 3200.0 + 91.3, bz / 3200.0 - 47.1, t * 0.4, 2);
			storm = smoothstep(s.stormThreshold(), s.stormThreshold() + 0.07, 0.5 + sn * 0.95);
			if (storm > 0.0) {
				strength = Math.max(strength, storm * (0.6 + 0.4 * n01));
			}
		}

		strength += s.convergence() * 2.5 * compression;

		if (stormOut != null) {
			stormOut[index] = (byte) Math.round(storm * 3.0);
		}

		// Detail can push a cloud's side out by about this much strength, so weaker spots are empty.
		if (strength < -0.3) {
			return 0L;
		}

		double positive = Math.max(0.0, strength);
		double maxHeight = s.thickness() * (0.25 + (MAX_HEIGHT_FACTOR - 0.25) * Math.pow(Math.min(1.0, positive), 0.4))
			* (1.0 + storm * (CloudShape.STORM_TOWER_FACTOR - 1.0));
		int h = s.cellHeight();
		double dx = bx / 52.0;
		double dz = bz / 52.0;
		long mask = 0L;
		for (int y = 0; y < s.layers(); y++) {
			double yb = (y + 0.5) * h;
			if (yb > maxHeight * 1.3) {
				break;
			}

			double d = this.detail(dx, yb / 44.0 - t * 2.0, dz);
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

		return mask;
	}
}
