package dev.nimbusclouds.client.cloud;

/**
 * Spatially varying wind without any saved state, so every player sees the same sky.
 *
 * <p>Instead of integrating a velocity over the world's whole age (which stretches the clouds
 * into streaks), it defines a bounded displacement field {@code D(x, z, t)}: clouds are looked up
 * at {@code q = c - D}. The visible local wind is {@code dD/dt}. D has two parts:
 * <ul>
 *   <li>a curl part (divergence free): swirls that turn the clouds in different directions;</li>
 *   <li>a gradient part: convergence lines where air (and cloud) piles up, and divergence zones
 *   where the sky opens. {@link FlowGrid} turns the compression into extra cloud strength, which
 *   is what makes neighbouring clouds grow into each other and merge.</li>
 * </ul>
 * The strain {@code grad D} is kept small enough that space never folds (J = det(I - grad D) > 0).
 * See docs/WIND_SIMULATION.md, option A.
 */
public final class WindField {
	/** Size of the wind systems, in blocks. */
	private static final double SCALE = 3000.0;
	/** Seconds per unit of noise time: how fast the wind pattern itself changes. */
	private static final double PERIOD = 600.0;
	/**
	 * Swirl displacement at full "wind variation", in blocks. The strain of D grows with both amplitudes;
	 * measured over millions of random points, places and times (pointwise, not on the coarse grid),
	 * {@code (swirl / MAX_SWIRL)^2 + (convergence / MAX_CONVERGENCE)^2 <= 1} keeps J above ~0.3 everywhere,
	 * so the constructor scales both down onto that ellipse when the two settings are high together.
	 */
	public static final double MAX_SWIRL = 175.0;
	/** Convergence displacement at full "convergence", in blocks. */
	public static final double MAX_CONVERGENCE = 85.0;
	private static final double EPS = 1.0 / 64.0;
	private static final double DT = 5.0;

	private final GradientNoise psi;
	private final GradientNoise phi;
	private final double swirl;
	private final double convergence;

	public WindField(long seed, double variation, double convergence) {
		this.psi = new GradientNoise(seed * 7919L + 101L);
		this.phi = new GradientNoise(seed * 104729L + 211L);
		double budget = variation * variation + convergence * convergence;
		double fit = budget > 1.0 ? 1.0 / Math.sqrt(budget) : 1.0;
		this.swirl = MAX_SWIRL * variation * fit;
		this.convergence = MAX_CONVERGENCE * convergence * fit;
	}

	/**
	 * @param out receives {displacementX, displacementZ, velocityX, velocityZ}, in blocks and blocks per second
	 */
	public void sample(double x, double z, double seconds, double[] out) {
		double[] plus = new double[2];
		double[] minus = new double[2];
		this.displacement(x, z, seconds / PERIOD, out);
		this.displacement(x, z, (seconds + DT) / PERIOD, plus);
		this.displacement(x, z, (seconds - DT) / PERIOD, minus);
		out[2] = (plus[0] - minus[0]) / (2.0 * DT);
		out[3] = (plus[1] - minus[1]) / (2.0 * DT);
	}

	private void displacement(double x, double z, double tau, double[] out) {
		double u = x / SCALE;
		double v = z / SCALE;
		double psiDx = (this.psi.fbm2(u + EPS, v, tau, 2) - this.psi.fbm2(u - EPS, v, tau, 2)) / (2.0 * EPS);
		double psiDz = (this.psi.fbm2(u, v + EPS, tau, 2) - this.psi.fbm2(u, v - EPS, tau, 2)) / (2.0 * EPS);
		double phiDx = (this.phi.fbm2(u + EPS, v, tau, 2) - this.phi.fbm2(u - EPS, v, tau, 2)) / (2.0 * EPS);
		double phiDz = (this.phi.fbm2(u, v + EPS, tau, 2) - this.phi.fbm2(u, v - EPS, tau, 2)) / (2.0 * EPS);
		out[0] = this.swirl * psiDz + this.convergence * phiDx;
		out[1] = -this.swirl * psiDx + this.convergence * phiDz;
	}
}
