package dev.nimbusclouds.client.terrain;

/**
 * Terrain for one mesh build, and how the clouds react to it.
 *
 * <p>Clouds live in cloud space (they drift with the wind), terrain in world space:
 * world = cloud position + {@code windOffset}, taken at the moment the mesh is built.
 *
 * @param grid        terrain heights
 * @param obstacles   peaks taller than the clouds can climb, or null
 * @param windOffsetX world X minus cloud-space X at build time, in blocks
 * @param windOffsetZ see windOffsetX
 * @param baseY       world Y of the cloud base
 * @param maxLift     how far the cloud deck may climb over a hill before the hill counts as a peak
 * @param windX       speed of the level's wind along X, in blocks per second (the local wind comes on top)
 * @param windZ       see windX
 */
public record TerrainContext(
	TerrainGrid grid, TerrainGrid.Obstacles obstacles, double windOffsetX, double windOffsetZ, double baseY, double maxLift, double windX,
	double windZ
) {
	/**
	 * How long a mesh drifts before the next one replaces it, in seconds: a wind step plus the build.
	 * Each column keeps clear of the terrain all along that path, not only where it starts.
	 */
	public static final double SWEEP_SECONDS = 12.0;
	private static final int SWEEP_SAMPLES = 6;

	/** Blocks of air kept between the terrain and the clouds. */
	public static final double CLEARANCE = 6.0;
	/** Width of the ring around a peak where the parted clouds are squeezed, in blocks. */
	public static final double PART_WIDTH = 112.0;
	/** How far into the peak the squeezed clouds come from, in blocks. */
	public static final double PART_PUSH = 56.0;

	/** Call on the mesher thread: computes the smoothed heights and the distance field. */
	public static TerrainContext create(
		TerrainGrid grid, double windOffsetX, double windOffsetZ, double baseY, double thickness, double windX, double windZ
	) {
		double maxLift = Math.max(24.0, thickness * 0.6);
		grid.prepare((float) (baseY + maxLift + CLEARANCE));
		return new TerrainContext(grid, grid.obstacles((float) (baseY + maxLift)), windOffsetX, windOffsetZ, baseY, maxLift, windX, windZ);
	}

	/**
	 * Fills {@code out} with the terrain a column meets while it drifts until the next mesh: the highest
	 * carve height, the highest lift height and the shortest distance to a peak along its path.
	 *
	 * @param worldX where the column is when the mesh's wind step begins
	 * @param flowX  local wind at the column, in blocks per second, on top of the level's wind
	 */
	public void sweep(double worldX, double worldZ, double flowX, double flowZ, double[] out, int at) {
		double vx = (this.windX + flowX) * SWEEP_SECONDS / (SWEEP_SAMPLES - 1);
		double vz = (this.windZ + flowZ) * SWEEP_SECONDS / (SWEEP_SAMPLES - 1);
		double carve = TerrainGrid.UNKNOWN;
		double lift = TerrainGrid.UNKNOWN;
		double peak = 1.0E6;
		for (int k = 0; k < SWEEP_SAMPLES; k++) {
			double x = worldX + vx * k;
			double z = worldZ + vz * k;
			carve = Math.max(carve, this.grid.carveHeight(x, z));
			lift = Math.max(lift, this.grid.liftHeight(x, z));
			if (this.obstacles != null) {
				peak = Math.min(peak, this.obstacles.distance(x, z));
			}
		}

		out[at] = carve;
		out[at + 1] = lift;
		out[at + 2] = peak;
	}

	/** Short summary for debugging. */
	public String describe() {
		return String.format("base=%.0f maxLift=%.0f peaks=%s %s", this.baseY, this.maxLift, this.obstacles != null, this.grid.describe());
	}
}
