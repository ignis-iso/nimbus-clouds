package dev.nimbusclouds.client.climate;

/**
 * Dry land as one cloud mesh sees it. Clouds live in cloud space (they drift with the wind), the land in
 * world space: world = cloud position + {@code windOffset}, taken when the mesh's wind step begins.
 *
 * @param grid        how dry the land is
 * @param windOffsetX world X minus cloud-space X, in blocks
 * @param windOffsetZ see windOffsetX
 * @param strength    how strongly dry land clears the sky, 0..1 (the setting)
 */
public record Aridity(AridityGrid grid, double windOffsetX, double windOffsetZ, double strength) {
	/** How much dry land weakens the clouds at this cloud-space position, 0..strength. */
	public double at(double cloudX, double cloudZ) {
		// The smoothed map spreads a desert out a little: sharpen it back so clouds clear over the desert, not around it.
		double d = Math.max(0.0, Math.min(1.0, (this.grid.at(cloudX + this.windOffsetX, cloudZ + this.windOffsetZ) - 0.2) / 0.6));
		return this.strength * d * d * (3.0 - 2.0 * d);
	}

	/** How much of what falls on the land under this cloud-space position is snow, 0..1 (smoothed over the biome edges). */
	public double snowAt(double cloudX, double cloudZ) {
		double c = Math.max(0.0, Math.min(1.0, (this.grid.coldAt(cloudX + this.windOffsetX, cloudZ + this.windOffsetZ) - 0.3) / 0.4));
		return c * c * (3.0 - 2.0 * c);
	}
}
