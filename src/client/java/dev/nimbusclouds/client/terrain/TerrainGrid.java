package dev.nimbusclouds.client.terrain;

import java.util.Arrays;

/**
 * Immutable snapshot of terrain heights around one cloud mesh, in world coordinates: the highest
 * block of every 4×4-block cell. Built on the client thread, read by the mesher threads.
 */
public final class TerrainGrid {
	/** Height used where the client has never seen the ground: far below any cloud. */
	public static final float UNKNOWN = -4096.0F;
	public static final TerrainGrid EMPTY = new TerrainGrid(0, 0, 0, new float[0]);
	static final int CELLS_PER_CHUNK = 4;
	/** Size of a cell, in blocks. */
	private static final float CELL = 16.0F / CELLS_PER_CHUNK;
	/** The smoothed heights for {@link #liftHeight} use whole chunks: the deck rises over hills, not over trees. */
	private static final float LIFT_CELL = 16.0F;
	/** How fast the smoothed height falls off away from a hill, in blocks per block. */
	private static final float LIFT_SLOPE = 0.8F;

	private final int originX;
	private final int originZ;
	private final int side;
	private final float[] heights;
	/** Chunk maxima spread out as gentle cones, so the cloud deck starts rising before it reaches a hill. */
	private volatile float[] lift = new float[0];

	TerrainGrid(int originX, int originZ, int side, float[] heights) {
		this.originX = originX;
		this.originZ = originZ;
		this.side = side;
		this.heights = heights;
	}

	/**
	 * Prepares {@link #liftHeight}. Costs a few ms, so it runs on the mesher thread.
	 *
	 * @param ceiling highest the deck can climb: taller ground counts as this tall, so the slope always fades out
	 */
	synchronized void computeLift(float ceiling) {
		if (this.lift.length > 0 || this.side == 0) {
			return;
		}

		int chunks = this.side / CELLS_PER_CHUNK;
		float[] maxima = new float[chunks * chunks];
		Arrays.fill(maxima, UNKNOWN);
		for (int j = 0; j < this.side; j++) {
			for (int i = 0; i < this.side; i++) {
				int k = i / CELLS_PER_CHUNK + j / CELLS_PER_CHUNK * chunks;
				maxima[k] = Math.max(maxima[k], Math.min(ceiling, this.heights[i + j * this.side]));
			}
		}

		// Max-minus-distance in two passes (like a chamfer distance transform): every chunk ends up
		// as tall as the highest cone of slope LIFT_SLOPE standing on any chunk.
		float[] lift = maxima;
		float straight = LIFT_SLOPE * LIFT_CELL;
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

	/** Highest ground near this point (interpolated between 4-block cells). */
	public float height(double worldX, double worldZ) {
		return bilinear(this.heights, this.side, CELL, this.originX, this.originZ, worldX, worldZ);
	}

	/** Ground smoothed over whole chunks and spread outwards: the height the cloud deck should clear. */
	public float liftHeight(double worldX, double worldZ) {
		return bilinear(this.lift, this.side / CELLS_PER_CHUNK, LIFT_CELL, this.originX, this.originZ, worldX, worldZ);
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
	 * Distance field to every cell taller than {@code level}: clouds part around those peaks.
	 *
	 * @return null when nothing is that tall
	 */
	public Obstacles obstacles(float level) {
		int n = this.heights.length;
		float far = 1.0E6F;
		float[] dist = new float[n];
		boolean any = false;
		for (int k = 0; k < n; k++) {
			boolean blocked = this.heights[k] > level;
			dist[k] = blocked ? 0.0F : far;
			any |= blocked;
		}

		if (!any) {
			return null;
		}

		// Two-pass chamfer distance transform, in blocks.
		float straight = CELL;
		float diagonal = CELL * 1.4142F;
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
			dist[k] -= CELL * 0.5F;
		}

		return new Obstacles(dist);
	}

	public final class Obstacles {
		/** Gradient step: a few cells, so the away-from-peak direction is smooth. */
		private static final double STEP = CELL * 2.0;
		private final float[] distance;

		private Obstacles(float[] distance) {
			this.distance = distance;
		}

		private float at(double worldX, double worldZ) {
			TerrainGrid grid = TerrainGrid.this;
			return bilinear(this.distance, grid.side, CELL, grid.originX, grid.originZ, worldX, worldZ);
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

			double gx = this.at(worldX + STEP, worldZ) - this.at(worldX - STEP, worldZ);
			double gz = this.at(worldX, worldZ + STEP) - this.at(worldX, worldZ - STEP);
			double len = Math.sqrt(gx * gx + gz * gz);
			boolean valid = len > 1.0E-6 && Math.abs(gx) < 1.0E5 && Math.abs(gz) < 1.0E5;
			out[at] = d;
			out[at + 1] = valid ? gx / len : 0.0;
			out[at + 2] = valid ? gz / len : 0.0;
		}
	}
}
