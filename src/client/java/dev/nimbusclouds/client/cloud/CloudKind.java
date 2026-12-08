package dev.nimbusclouds.client.cloud;

/**
 * The cloud levels Nimbus draws. Each one is its own mesh at its own height, with its own voxel
 * size and look; only the low level reacts to terrain.
 *
 * @param altitude       height of the level's base above the low cloud base, in blocks
 * @param widthScale     voxel width relative to the configured voxel width
 * @param layers         voxel layers in the level (its thickness, with the configured voxel height)
 * @param windFactor     wind speed relative to the low level (winds are stronger higher up)
 * @param radiusFactor   view distance relative to the low level (high clouds are seen from farther)
 * @param opacity        opacity relative to the configured opacity
 * @param iridescence    0..1, rainbow sheen at sunrise and sunset (nacreous clouds)
 * @param softShading    0..1, how much of the self-shadowing is washed out (thin clouds are lit through)
 */
public enum CloudKind {
	/** Cumulus and cumulonimbus: the tall voxel clouds, with storm cells. */
	CUMULUS(0, 1, 0, 1.0, 1.0, 1.0F, 0.0F, 0.0F),
	/** Altocumulus ("mackerel sky") that becomes a grey altostratus sheet in rain. */
	ALTOCUMULUS(220, 2, 3, 1.5, 1.3, 0.92F, 0.0F, 0.35F),
	/** Cirrus: long thin streaks of ice drawn out by the high wind. */
	CIRRUS(480, 2, 1, 2.2, 1.6, 0.5F, 0.0F, 0.8F),
	/** Polar stratospheric (nacreous) clouds: rare, wavy, iridescent at twilight. */
	STRATOSPHERIC(900, 4, 1, 0.6, 2.0, 0.42F, 1.0F, 1.0F);

	public final int altitude;
	public final int widthScale;
	public final int fixedLayers;
	public final double windFactor;
	public final double radiusFactor;
	public final float opacity;
	public final float iridescence;
	public final float softShading;

	CloudKind(int altitude, int widthScale, int layers, double windFactor, double radiusFactor, float opacity, float iridescence, float softShading) {
		this.altitude = altitude;
		this.widthScale = widthScale;
		this.fixedLayers = layers;
		this.windFactor = windFactor;
		this.radiusFactor = radiusFactor;
		this.opacity = opacity;
		this.iridescence = iridescence;
		this.softShading = softShading;
	}

	/** Decorrelates the noise of different levels. */
	public long seed(long seed) {
		return seed ^ (this.ordinal() * 0x5DEECE66DL + 0x2545F4914F6CDD1DL * this.ordinal());
	}
}
