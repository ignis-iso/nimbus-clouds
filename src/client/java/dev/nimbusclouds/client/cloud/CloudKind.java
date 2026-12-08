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
 * @param heightScale    voxel height relative to the configured voxel height
 */
public enum CloudKind {
	/** Cumulus and cumulonimbus: the tall voxel clouds, with storm cells. */
	CUMULUS(0, 1, 0, 1.0, 1.0, 1.0F, 0.0F, 0.0F),
	/** Altocumulus ("mackerel sky") that becomes a grey altostratus sheet in rain. */
	ALTOCUMULUS(220, 2, 3, 1.5, 1.3, 0.92F, 0.0F, 0.35F),
	/** Cirrus: long thin streaks of ice drawn out by the high wind. */
	// Cirrus sit at the tropopause, where the anvils of the giant storms spread out.
	CIRRUS(780, 2, 1, 2.2, 1.6, 0.5F, 0.0F, 0.8F),
	/** Polar stratospheric (nacreous) clouds: rare, wavy, iridescent at twilight. */
	// Nacreous clouds are in the stratosphere, above any storm.
	STRATOSPHERIC(1300, 4, 1, 0.6, 2.0, 0.42F, 1.0F, 1.0F),
	/**
	 * Giant cumulonimbus: towers up to about a kilometre with an anvil on top, seen from far away.
	 * Same clouds space, wind and noise as the low level (they rise out of it); much bigger voxels.
	 */
	CUMULONIMBUS(0, 4, CloudShape.MAX_LAYERS, 1.0, 1.5, 1.0F, 0.0F, 0.0F, 4);

	public final int altitude;
	public final int widthScale;
	public final int fixedLayers;
	public final double windFactor;
	public final double radiusFactor;
	public final float opacity;
	public final float iridescence;
	public final float softShading;
	public final int heightScale;

	CloudKind(int altitude, int widthScale, int layers, double windFactor, double radiusFactor, float opacity, float iridescence, float softShading) {
		this(altitude, widthScale, layers, windFactor, radiusFactor, opacity, iridescence, softShading, 1);
	}

	CloudKind(
		int altitude, int widthScale, int layers, double windFactor, double radiusFactor, float opacity, float iridescence, float softShading, int heightScale
	) {
		this.altitude = altitude;
		this.widthScale = widthScale;
		this.fixedLayers = layers;
		this.windFactor = windFactor;
		this.radiusFactor = radiusFactor;
		this.opacity = opacity;
		this.iridescence = iridescence;
		this.softShading = softShading;
		this.heightScale = heightScale;
	}

	/** Decorrelates the noise of different levels. */
	public long seed(long seed) {
		if (this == CUMULONIMBUS) {
			// The giant storms and the low clouds must agree on where the storms stand.
			return seed;
		}

		return seed ^ (this.ordinal() * 0x5DEECE66DL + 0x2545F4914F6CDD1DL * this.ordinal());
	}

	/** Whether this level thins out over dry land. Cirrus and the stratospheric clouds form far above any moisture the land gives. */
	public boolean thinsOverDryLand() {
		return this == CUMULUS || this == ALTOCUMULUS || this == CUMULONIMBUS;
	}
}
