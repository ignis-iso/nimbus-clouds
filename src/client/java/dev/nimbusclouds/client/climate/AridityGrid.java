package dev.nimbusclouds.client.climate;

/**
 * Immutable snapshot of how dry the land is around the camera, in world coordinates: one value per
 * {@link AridityMap#CELL}-block cell, 0 (rain falls) to 1 (desert, savanna, badlands), already smoothed
 * so clouds thin out gradually towards a dry region instead of stopping on a line. Read by the mesher threads.
 */
public final class AridityGrid {
	public static final AridityGrid EMPTY = new AridityGrid(0, 0, 0, new float[0]);

	/** World X of the first cell's corner, in cells. */
	private final int originX;
	private final int originZ;
	private final int side;
	private final float[] values;

	AridityGrid(int originX, int originZ, int side, float[] values) {
		this.originX = originX;
		this.originZ = originZ;
		this.side = side;
		this.values = values;
	}

	public boolean isEmpty() {
		return this.side < 2;
	}

	/** How dry the land is under this world position, 0..1; 0 where nothing is known. */
	public double at(double worldX, double worldZ) {
		if (this.side < 2) {
			return 0.0;
		}

		double gx = worldX / AridityMap.CELL - 0.5 - this.originX;
		double gz = worldZ / AridityMap.CELL - 0.5 - this.originZ;
		int i = (int) Math.floor(gx);
		int j = (int) Math.floor(gz);
		if (i < 0 || j < 0 || i >= this.side - 1 || j >= this.side - 1) {
			return 0.0;
		}

		double fx = gx - i;
		double fz = gz - j;
		int k = i + j * this.side;
		double a = this.values[k] + (this.values[k + 1] - this.values[k]) * fx;
		double b = this.values[k + this.side] + (this.values[k + this.side + 1] - this.values[k + this.side]) * fx;
		return a + (b - a) * fz;
	}

	/** Short summary for debugging. */
	public String describe() {
		int dry = 0;
		for (float v : this.values) {
			if (v > 0.5F) {
				dry++;
			}
		}

		return "aridity cells=" + this.values.length + " dry=" + dry;
	}
}
