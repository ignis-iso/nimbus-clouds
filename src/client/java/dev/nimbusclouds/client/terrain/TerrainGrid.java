package dev.nimbusclouds.client.terrain;

import java.util.Arrays;

/**
 * Immutable snapshot of terrain heights around one cloud mesh, in world coordinates: the highest
 * block of every cell (4×4 blocks for the detailed clouds; coarser for the distant ones, see
 * {@link #coarse}). Built on the client thread, read by the mesher threads.
 *
 * <p>Two scales are derived from it, because clouds react to them differently:
 * <ul>
 *   <li>the <b>massif</b>: averages over 4×4 cells (a chunk, at the finest scale) smoothed over 3×3 of them. Only mountains and big hills
 *   register here; the cloud deck climbs over them, caps them and parts around their peaks;</li>
 *   <li>the <b>carve</b> heights: the fine cells grown by one cell. Clouds only ever lose voxels
 *   to them (trees, houses, towers), they never grow or rise because of them.</li>
 * </ul>
 */
public final class TerrainGrid {
	/** Height used where the client has never seen the ground: far below any cloud. */
	public static final float UNKNOWN = -4096.0F;
	public static final TerrainGrid EMPTY = new TerrainGrid(0, 0, 0, new float[0]);
	static final int CELLS_PER_CHUNK = 4;
	/** How fast the smoothed height falls off away from a hill, in blocks per block. */
	private static final float LIFT_SLOPE = 0.8F;

	private final int originX;
	private final int originZ;
	private final int side;
	/** Size of a cell, in blocks. */
	private final float cell;
	/** The massif and lift fields use blocks of 4×4 cells (whole chunks at the finest scale). */
	private final float chunk;
	private final float[] heights;
	private volatile float[] carve = new float[0];
	private volatile float[] massif = new float[0];
	/** Massif spread out as gentle cones, so the cloud deck starts rising before it reaches a hill. */
	private volatile float[] lift = new float[0];

	TerrainGrid(int originX, int originZ, int side, float[] heights) {
		this(originX, originZ, side, 4, heights);
	}

	private TerrainGrid(int originX, int originZ, int side, int cellBlocks, float[] heights) {
		this.originX = originX;
		this.originZ = originZ;
		this.side = side;
		this.cell = cellBlocks;
		this.chunk = cellBlocks * CELLS_PER_CHUNK;
		this.heights = heights;
	}

	/**
	 * A grid of bigger cells, for the distant clouds: their voxels are wide, and the land they cover
	 * is too big for 4-block cells.
	 *
	 * @param side cells per side, a multiple of 4
	 * @param heights highest block of each cell, x fastest, {@link #UNKNOWN} where nothing is known
	 */
	public static TerrainGrid coarse(int originX, int originZ, int side, int cellBlocks, float[] heights) {
		return new TerrainGrid(originX, originZ, side, cellBlocks, heights);
	}

	/**
	 * Derives the carve, massif and lift fields. Costs a few ms, so it runs on the mesher thread.
	 *
	 * @param ceiling highest the deck can climb: taller ground counts as this tall, so the slope always fades out
	 */
	synchronized void prepare(float ceiling) {
		if (this.lift.length > 0 || this.side == 0) {
			return;
		}

		int n = this.side;
		float[] carve = new float[n * n];
		for (int j = 0; j < n; j++) {
			for (int i = 0; i < n; i++) {
				float best = UNKNOWN;
				for (int dj = Math.max(0, j - 1); dj <= Math.min(n - 1, j + 1); dj++) {
					for (int di = Math.max(0, i - 1); di <= Math.min(n - 1, i + 1); di++) {
						best = Math.max(best, this.heights[di + dj * n]);
					}
				}

				carve[i + j * n] = best;
			}
		}

		int chunks = n / CELLS_PER_CHUNK;
		float[] mean = new float[chunks * chunks];
		for (int cj = 0; cj < chunks; cj++) {
			for (int ci = 0; ci < chunks; ci++) {
				float sum = 0.0F;
				int known = 0;
				for (int c = 0; c < CELLS_PER_CHUNK * CELLS_PER_CHUNK; c++) {
					float h = this.heights[ci * CELLS_PER_CHUNK + c % CELLS_PER_CHUNK + (cj * CELLS_PER_CHUNK + c / CELLS_PER_CHUNK) * n];
					if (h > UNKNOWN) {
						sum += h;
						known++;
					}
				}

				mean[ci + cj * chunks] = known > 0 ? sum / known : UNKNOWN;
			}
		}

		float[] massif = new float[mean.length];
		for (int cj = 0; cj < chunks; cj++) {
			for (int ci = 0; ci < chunks; ci++) {
				float sum = 0.0F;
				float weights = 0.0F;
				for (int dj = -1; dj <= 1; dj++) {
					for (int di = -1; di <= 1; di++) {
						int x = ci + di;
						int z = cj + dj;
						if (x >= 0 && z >= 0 && x < chunks && z < chunks && mean[x + z * chunks] > UNKNOWN) {
							float w = (di == 0 ? 2.0F : 1.0F) * (dj == 0 ? 2.0F : 1.0F);
							sum += mean[x + z * chunks] * w;
							weights += w;
						}
					}
				}

				massif[ci + cj * chunks] = mean[ci + cj * chunks] > UNKNOWN && weights > 0.0F ? sum / weights : UNKNOWN;
			}
		}

		// Max-minus-distance in two passes (like a chamfer distance transform): every chunk ends up
		// as tall as the highest cone of slope LIFT_SLOPE standing on any chunk.
		float[] lift = new float[massif.length];
		for (int k = 0; k < lift.length; k++) {
			lift[k] = Math.min(ceiling, massif[k]);
		}

		float straight = LIFT_SLOPE * this.chunk;
		float diagonal = straight * 1.4142F;
		int s = chunks;
		for (int j = 0; j < s; j++) {
			for (int i = 0; i < s; i++) {
				int k = i + j * s;
				if (i > 0) lift[k] = Math.max(lift[k], lift[k - 1] - straight);
				if (j > 0) lift[k] = Math.max(lift[k], lift[k - s] - straight);
				if (i > 0 && j > 0) lift[k] = Math.max(lift[k], lift[k - s - 1] - diagonal);
				if (i < s - 1 && j > 0) lift[k] = Math.max(lift[k], lift[k - s + 1] - diagonal);
			}
		}

		for (int j = s - 1; j >= 0; j--) {
			for (int i = s - 1; i >= 0; i--) {
				int k = i + j * s;
				if (i < s - 1) lift[k] = Math.max(lift[k], lift[k + 1] - straight);
				if (j < s - 1) lift[k] = Math.max(lift[k], lift[k + s] - straight);
				if (i < s - 1 && j < s - 1) lift[k] = Math.max(lift[k], lift[k + s + 1] - diagonal);
				if (i > 0 && j < s - 1) lift[k] = Math.max(lift[k], lift[k + s - 1] - diagonal);
			}
		}

		this.carve = carve;
		this.massif = massif;
		this.lift = lift;
	}

	/** Short summary for debugging. */
	public String describe() {
		int known = 0;
		float max = UNKNOWN;
		for (float h : this.heights) {
			if (h > UNKNOWN) {
				known++;
				max = Math.max(max, h);
			}
		}

		return "cells=" + known + "/" + this.heights.length + " maxY=" + max;
	}

	public boolean isEmpty() {
		return this.side == 0;
	}

	/** Highest block near this point, grown by one cell: clouds keep clear of it. */
	public float carveHeight(double worldX, double worldZ) {
		return bilinear(this.carve, this.side, this.cell, this.originX, this.originZ, worldX, worldZ);
	}

	/** Large-scale terrain (mountains, big hills), without buildings or trees. */
	public float massifHeight(double worldX, double worldZ) {
		return bilinear(this.massif, this.side / CELLS_PER_CHUNK, this.chunk, this.originX, this.originZ, worldX, worldZ);
	}

	/** Massif spread outwards: the height the cloud deck should clear. */
	public float liftHeight(double worldX, double worldZ) {
		return bilinear(this.lift, this.side / CELLS_PER_CHUNK, this.chunk, this.originX, this.originZ, worldX, worldZ);
	}

	private static float bilinear(float[] values, int side, float cell, int originX, int originZ, double worldX, double worldZ) {
		if (side < 2 || values.length < side * side) {
			return UNKNOWN;
		}

		double gx = (worldX - originX) / cell - 0.5;
		double gz = (worldZ - originZ) / cell - 0.5;
		int i = (int) Math.floor(gx);
		int j = (int) Math.floor(gz);
		if (i < 0 || j < 0 || i >= side - 1 || j >= side - 1) {
			return UNKNOWN;
		}

		float fx = (float) (gx - i);
		float fz = (float) (gz - j);
		int k = i + j * side;
		float a = values[k] + (values[k + 1] - values[k]) * fx;
		float b = values[k + side] + (values[k + side + 1] - values[k + side]) * fx;
		return a + (b - a) * fz;
	}

	/**
	 * Distance field to every place where the massif is taller than {@code level}: clouds part around those peaks.
	 * Call after {@link #prepare}.
	 *
	 * @return null when nothing is that tall
	 */
	public Obstacles obstacles(float level) {
		int n = this.heights.length;
		float far = 1.0E6F;
		float[] dist = new float[n];
		boolean any = false;
		for (int k = 0; k < n; k++) {
			double x = this.originX + (k % this.side + 0.5) * this.cell;
			double z = this.originZ + (k / this.side + 0.5) * this.cell;
			boolean blocked = this.massifHeight(x, z) > level;
			dist[k] = blocked ? 0.0F : far;
			any |= blocked;
		}

		if (!any) {
			return null;
		}

		// Two-pass chamfer distance transform, in blocks.
		float straight = this.cell;
		float diagonal = this.cell * 1.4142F;
		int s = this.side;
		for (int j = 0; j < s; j++) {
			for (int i = 0; i < s; i++) {
				int k = i + j * s;
				if (i > 0) dist[k] = Math.min(dist[k], dist[k - 1] + straight);
				if (j > 0) dist[k] = Math.min(dist[k], dist[k - s] + straight);
				if (i > 0 && j > 0) dist[k] = Math.min(dist[k], dist[k - s - 1] + diagonal);
				if (i < s - 1 && j > 0) dist[k] = Math.min(dist[k], dist[k - s + 1] + diagonal);
			}
		}

		for (int j = s - 1; j >= 0; j--) {
			for (int i = s - 1; i >= 0; i--) {
				int k = i + j * s;
				if (i < s - 1) dist[k] = Math.min(dist[k], dist[k + 1] + straight);
				if (j < s - 1) dist[k] = Math.min(dist[k], dist[k + s] + straight);
				if (i < s - 1 && j < s - 1) dist[k] = Math.min(dist[k], dist[k + s + 1] + diagonal);
				if (i > 0 && j < s - 1) dist[k] = Math.min(dist[k], dist[k + s - 1] + diagonal);
			}
		}

		// A blocked cell's own centre is 0; its edge is half a cell out.
		for (int k = 0; k < n; k++) {
			dist[k] -= this.cell * 0.5F;
		}

		return new Obstacles(dist);
	}

	public final class Obstacles {
		private final float[] distance;
		/** Gradient step: a few cells, so the away-from-peak direction is smooth. */
		private final double step = TerrainGrid.this.cell * 2.0;

		private Obstacles(float[] distance) {
			this.distance = distance;
		}

		private float at(double worldX, double worldZ) {
			TerrainGrid grid = TerrainGrid.this;
			return bilinear(this.distance, grid.side, grid.cell, grid.originX, grid.originZ, worldX, worldZ);
		}

		/** Distance to the nearest peak, in blocks (negative inside); very large where unknown or far. */
		public double distance(double worldX, double worldZ) {
			float d = this.at(worldX, worldZ);
			return d == UNKNOWN || d > 1.0E5F ? 1.0E6 : d;
		}

		/**
		 * @param out receives, from {@code at}: distance to the nearest peak (blocks, negative inside), away-from-peak direction x, z
		 */
		public void sample(double worldX, double worldZ, double[] out, int at) {
			float d = this.at(worldX, worldZ);
			if (d == UNKNOWN || d > 1.0E5F) {
				out[at] = 1.0E6;
				out[at + 1] = 0.0;
				out[at + 2] = 0.0;
				return;
			}

			double gx = this.at(worldX + this.step, worldZ) - this.at(worldX - this.step, worldZ);
			double gz = this.at(worldX, worldZ + this.step) - this.at(worldX, worldZ - this.step);
			double len = Math.sqrt(gx * gx + gz * gz);
			boolean valid = len > 1.0E-6 && Math.abs(gx) < 1.0E5 && Math.abs(gz) < 1.0E5;
			out[at] = d;
			out[at + 1] = valid ? gx / len : 0.0;
			out[at + 2] = valid ? gz / len : 0.0;
		}
	}
}
