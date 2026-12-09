package dev.nimbusclouds.client.climate;

/**
 * Immutable snapshot of how dry the land is around the camera, in world coordinates: one value per
 * {@link AridityMap#CELL}-block cell, 0 (rain falls) to 1 (desert, savanna, badlands), already smoothed
 * so clouds thin out gradually towards a dry region instead of stopping on a line. Read by the mesher threads.
 * It also carries how humid the land is, smoothed the same way, for the volumetric fog.
 */
public final class AridityGrid {
	public static final AridityGrid EMPTY = new AridityGrid(0, 0, 0, new float[0], new float[0], new float[0]);

	/** World X of the first cell's corner, in cells. */
	private final int originX;
	private final int originZ;
	private final int side;
	private final float[] values;
	/** How humid the land is per cell, 0..1 (see AridityMap's wet), smoothed like the dryness. */
	private final float[] wet;
	/** How cold the land is per cell, 0..1 (1: snow falls there), smoothed the same way. */
	private final float[] cold;

	AridityGrid(int originX, int originZ, int side, float[] values, float[] wet, float[] cold) {
		this.originX = originX;
		this.originZ = originZ;
		this.side = side;
		this.values = values;
		this.wet = wet;
		this.cold = cold;
	}

	public boolean isEmpty() {
		return this.side < 2;
	}

	/** How dry the land is under this world position, 0..1; 0 where nothing is known. */
	public double at(double worldX, double worldZ) {
		return this.sample(this.values, worldX, worldZ);
	}

	/** How humid the land is under this world position, 0..1; 0 where nothing is known. */
	public double humidityAt(double worldX, double worldZ) {
		return this.sample(this.wet, worldX, worldZ);
	}

	/** How cold the land is under this world position, 0..1 (above 0.5 snow falls); 0 where nothing is known. */
	public double coldAt(double worldX, double worldZ) {
		return this.sample(this.cold, worldX, worldZ);
	}

	private double sample(float[] values, double worldX, double worldZ) {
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
		double a = values[k] + (values[k + 1] - values[k]) * fx;
		double b = values[k + this.side] + (values[k + this.side + 1] - values[k + this.side]) * fx;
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

		int wet = 0;
		for (float v : this.wet) {
			if (v > 0.5F) {
				wet++;
			}
		}

		return "aridity cells=" + this.values.length + " dry=" + dry + " wet=" + wet;
	}
}
