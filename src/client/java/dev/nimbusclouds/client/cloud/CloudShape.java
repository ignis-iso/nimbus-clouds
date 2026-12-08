package dev.nimbusclouds.client.cloud;

/**
 * Everything that decides which cloud voxels are filled and how they are lit. Two equal shapes
 * always produce the same mesh, so the renderer only rebuilds when this record changes.
 *
 * @param seed           noise seed
 * @param cellWidth      horizontal voxel size in blocks
 * @param cellHeight     vertical voxel size in blocks
 * @param layers         number of voxel layers (at most {@link #MAX_LAYERS})
 * @param coverage       fraction of the sky covered, 0..1 (already includes weather)
 * @param thickness      average cloud thickness in blocks
 * @param stormThreshold noise level above which storm cells form; above 1 disables storms
 * @param time           evolution time in noise units, quantised by the renderer
 * @param lightX         direction towards the sun (or moon), quantised, used for self-shadowing
 * @param lightY         see lightX
 * @param lightZ         see lightX
 * @param windTime       world time in seconds (quantised) at which the wind field is sampled
 * @param windVariation  0..1, how much the local wind deviates from the mean wind (swirls)
 * @param convergence    0..1, how strongly converging air piles clouds up and merges them
 * @param kind           which cloud level this is
 * @param windAngle      mean wind direction in radians (cirrus streaks line up with it)
 * @param giantStorms    0..1, chance that a giant cumulonimbus grows in each cell of its grid (0 = none)
 */
public record CloudShape(
	long seed, int cellWidth, int cellHeight, int layers, double coverage, double thickness, double stormThreshold, double time,
	float lightX, float lightY, float lightZ, double windTime, double windVariation, double convergence, CloudKind kind, double windAngle,
	double giantStorms
) {
	public boolean hasWind() {
		return this.windVariation > 0.0 || this.convergence > 0.0;
	}

	/** One bit per layer in a long; the top bits stay free so shifts never wrap. */
	public static final int MAX_LAYERS = 62;
	/** Storm towers can reach this many times the normal height. */
	public static final double STORM_TOWER_FACTOR = 2.6;

	/** Tallest possible column: strength 1, full storm, detail noise at its peak (see CloudField). */
	public static int layersFor(double thickness, int cellHeight) {
		int layers = (int) Math.ceil(thickness * CloudField.MAX_HEIGHT_FACTOR * STORM_TOWER_FACTOR * 1.3 / cellHeight) + 1;
		return Math.max(2, Math.min(MAX_LAYERS, layers));
	}
}
