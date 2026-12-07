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
 */
public record TerrainContext(
	TerrainGrid grid, TerrainGrid.Obstacles obstacles, double windOffsetX, double windOffsetZ, double baseY, double maxLift
) {
	/** Blocks of air kept between the terrain and the clouds. */
	public static final double CLEARANCE = 6.0;
	/** Width of the ring around a peak where the parted clouds are squeezed, in blocks. */
	public static final double PART_WIDTH = 112.0;
	/** How far into the peak the squeezed clouds come from, in blocks. */
	public static final double PART_PUSH = 56.0;

	/** Call on the mesher thread: computes the smoothed heights and the distance field. */
	public static TerrainContext create(TerrainGrid grid, double windOffsetX, double windOffsetZ, double baseY, double thickness) {
		double maxLift = Math.max(24.0, thickness * 0.6);
		grid.computeLift((float) (baseY + maxLift + CLEARANCE));
		return new TerrainContext(grid, grid.obstacles((float) (baseY + maxLift)), windOffsetX, windOffsetZ, baseY, maxLift);
	}

	/** Short summary for debugging. */
	public String describe() {
		return String.format("base=%.0f maxLift=%.0f peaks=%s %s", this.baseY, this.maxLift, this.obstacles != null, this.grid.describe());
	}
}
