package dev.nimbusclouds.client.cloud;

/**
 * Small, allocation-free Perlin-style gradient noise in 2D and 3D, seeded so every
 * player who uses the same seed sees the same sky. Output is roughly in [-1, 1].
 */
public final class GradientNoise {
	private final int[] perm = new int[512];

	public GradientNoise(long seed) {
		int[] p = new int[256];
		for (int i = 0; i < 256; i++) {
			p[i] = i;
		}

		long state = seed ^ 0x5DEECE66DL;
		for (int i = 255; i > 0; i--) {
			state = state * 6364136223846793005L + 1442695040888963407L;
			int j = (int) ((state >>> 33) % (i + 1));
			int tmp = p[i];
			p[i] = p[j];
			p[j] = tmp;
		}

		for (int i = 0; i < 512; i++) {
			this.perm[i] = p[i & 255];
		}
	}

	private static double fade(double t) {
		return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
	}

	private static double lerp(double t, double a, double b) {
		return a + t * (b - a);
	}

	private static double grad2(int hash, double x, double y) {
		return switch (hash & 7) {
			case 0 -> x + y;
			case 1 -> -x + y;
			case 2 -> x - y;
			case 3 -> -x - y;
			case 4 -> x;
			case 5 -> -x;
			case 6 -> y;
			default -> -y;
		};
	}

	/**
	 * The gradient of each hash as factors of x, y and z (one of them 0): the same sums as Perlin's
	 * branches (u ± v), without the branches, which the random hashes keep mispredicting.
	 */
	private static final double[] GRAD_X = new double[16];
	private static final double[] GRAD_Y = new double[16];
	private static final double[] GRAD_Z = new double[16];

	static {
		for (int h = 0; h < 16; h++) {
			double[] u = h < 8 ? GRAD_X : GRAD_Y;
			double[] v = h < 4 ? GRAD_Y : (h == 12 || h == 14 ? GRAD_X : GRAD_Z);
			u[h] = (h & 1) == 0 ? 1.0 : -1.0;
			v[h] = (h & 2) == 0 ? 1.0 : -1.0;
		}
	}

	private static double grad3(int hash, double x, double y, double z) {
		int h = hash & 15;
		return GRAD_X[h] * x + GRAD_Y[h] * y + GRAD_Z[h] * z;
	}

	/** Math.floor for the noise's coordinates, without the call (same result for any int-sized value). */
	private static int floor(double x) {
		int i = (int) x;
		return x < i ? i - 1 : i;
	}

	public double noise2(double x, double y) {
		int xi = floor(x);
		int yi = floor(y);
		double xf = x - xi;
		double yf = y - yi;
		xi &= 255;
		yi &= 255;
		double u = fade(xf);
		double v = fade(yf);
		int[] p = this.perm;
		int aa = p[p[xi] + yi];
		int ab = p[p[xi] + yi + 1];
		int ba = p[p[xi + 1] + yi];
		int bb = p[p[xi + 1] + yi + 1];
		double x1 = lerp(u, grad2(aa, xf, yf), grad2(ba, xf - 1.0, yf));
		double x2 = lerp(u, grad2(ab, xf, yf - 1.0), grad2(bb, xf - 1.0, yf - 1.0));
		return lerp(v, x1, x2) * 0.7;
	}

	public double noise3(double x, double y, double z) {
		int xi = floor(x);
		int yi = floor(y);
		int zi = floor(z);
		double xf = x - xi;
		double yf = y - yi;
		double zf = z - zi;
		xi &= 255;
		yi &= 255;
		zi &= 255;
		double u = fade(xf);
		double v = fade(yf);
		double w = fade(zf);
		int[] p = this.perm;
		int a = p[xi] + yi;
		int aa = p[a] + zi;
		int ab = p[a + 1] + zi;
		int b = p[xi + 1] + yi;
		int ba = p[b] + zi;
		int bb = p[b + 1] + zi;
		double x1 = lerp(u, grad3(p[aa], xf, yf, zf), grad3(p[ba], xf - 1.0, yf, zf));
		double x2 = lerp(u, grad3(p[ab], xf, yf - 1.0, zf), grad3(p[bb], xf - 1.0, yf - 1.0, zf));
		double y1 = lerp(v, x1, x2);
		x1 = lerp(u, grad3(p[aa + 1], xf, yf, zf - 1.0), grad3(p[ba + 1], xf - 1.0, yf, zf - 1.0));
		x2 = lerp(u, grad3(p[ab + 1], xf, yf - 1.0, zf - 1.0), grad3(p[bb + 1], xf - 1.0, yf - 1.0, zf - 1.0));
		double y2 = lerp(v, x1, x2);
		return lerp(w, y1, y2);
	}

	/**
	 * 3D noise along a vertical line (fixed x and z), for many heights: exactly {@link #noise3}, with
	 * what depends only on x and z worked out once, and the corner hashes kept while y stays in the
	 * same lattice cell. Not thread-safe: one per thread and line.
	 */
	public final class Line {
		private int xi;
		private int zi;
		private double xf;
		private double zf;
		private double u;
		private double w;
		private int lastYi = Integer.MIN_VALUE;
		private int haa;
		private int hba;
		private int hab;
		private int hbb;
		private int haa1;
		private int hba1;
		private int hab1;
		private int hbb1;

		/** Moves the line to (x, z). */
		public Line at(double x, double z) {
			int xi = floor(x);
			int zi = floor(z);
			this.xf = x - xi;
			this.zf = z - zi;
			this.xi = xi & 255;
			this.zi = zi & 255;
			this.u = fade(this.xf);
			this.w = fade(this.zf);
			this.lastYi = Integer.MIN_VALUE;
			return this;
		}

		/** The same as {@code noise3(x, y, z)} at this line's x and z. */
		public double noise(double y) {
			int yi = floor(y);
			double yf = y - yi;
			yi &= 255;
			if (yi != this.lastYi) {
				int[] p = GradientNoise.this.perm;
				int a = p[this.xi] + yi;
				int aa = p[a] + this.zi;
				int ab = p[a + 1] + this.zi;
				int b = p[this.xi + 1] + yi;
				int ba = p[b] + this.zi;
				int bb = p[b + 1] + this.zi;
				this.haa = p[aa] & 15;
				this.hba = p[ba] & 15;
				this.hab = p[ab] & 15;
				this.hbb = p[bb] & 15;
				this.haa1 = p[aa + 1] & 15;
				this.hba1 = p[ba + 1] & 15;
				this.hab1 = p[ab + 1] & 15;
				this.hbb1 = p[bb + 1] & 15;
				this.lastYi = yi;
			}

			double xf = this.xf;
			double zf = this.zf;
			double u = this.u;
			double v = fade(yf);
			double x1 = lerp(u, grad3(this.haa, xf, yf, zf), grad3(this.hba, xf - 1.0, yf, zf));
			double x2 = lerp(u, grad3(this.hab, xf, yf - 1.0, zf), grad3(this.hbb, xf - 1.0, yf - 1.0, zf));
			double y1 = lerp(v, x1, x2);
			x1 = lerp(u, grad3(this.haa1, xf, yf, zf - 1.0), grad3(this.hba1, xf - 1.0, yf, zf - 1.0));
			x2 = lerp(u, grad3(this.hab1, xf, yf - 1.0, zf - 1.0), grad3(this.hbb1, xf - 1.0, yf - 1.0, zf - 1.0));
			double y2 = lerp(v, x1, x2);
			return lerp(this.w, y1, y2);
		}
	}

	public Line line() {
		return new Line();
	}

	/**
	 * 3D noise over a horizontal plane (fixed y), for many points: exactly {@link #noise3}, with what
	 * depends only on y worked out once, and the corner hashes kept while x and z stay in the same
	 * lattice cell (neighbouring columns usually do). Not thread-safe: one per thread.
	 */
	public final class Plane {
		private final int yi;
		private final double yf;
		private final double v;
		private int lastXi = Integer.MIN_VALUE;
		private int lastZi = Integer.MIN_VALUE;
		private int haa;
		private int hba;
		private int hab;
		private int hbb;
		private int haa1;
		private int hba1;
		private int hab1;
		private int hbb1;

		Plane(double y) {
			int yi = floor(y);
			this.yf = y - yi;
			this.yi = yi & 255;
			this.v = fade(this.yf);
		}

		/** The same as {@code noise3(x, y, z)} at this plane's y. */
		public double noise(double x, double z) {
			int xi = floor(x);
			int zi = floor(z);
			double xf = x - xi;
			double zf = z - zi;
			xi &= 255;
			zi &= 255;
			if (xi != this.lastXi || zi != this.lastZi) {
				int[] p = GradientNoise.this.perm;
				int a = p[xi] + this.yi;
				int aa = p[a] + zi;
				int ab = p[a + 1] + zi;
				int b = p[xi + 1] + this.yi;
				int ba = p[b] + zi;
				int bb = p[b + 1] + zi;
				this.haa = p[aa] & 15;
				this.hba = p[ba] & 15;
				this.hab = p[ab] & 15;
				this.hbb = p[bb] & 15;
				this.haa1 = p[aa + 1] & 15;
				this.hba1 = p[ba + 1] & 15;
				this.hab1 = p[ab + 1] & 15;
				this.hbb1 = p[bb + 1] & 15;
				this.lastXi = xi;
				this.lastZi = zi;
			}

			double yf = this.yf;
			double u = fade(xf);
			double w = fade(zf);
			double v = this.v;
			double x1 = lerp(u, grad3(this.haa, xf, yf, zf), grad3(this.hba, xf - 1.0, yf, zf));
			double x2 = lerp(u, grad3(this.hab, xf, yf - 1.0, zf), grad3(this.hbb, xf - 1.0, yf - 1.0, zf));
			double y1 = lerp(v, x1, x2);
			x1 = lerp(u, grad3(this.haa1, xf, yf, zf - 1.0), grad3(this.hba1, xf - 1.0, yf, zf - 1.0));
			x2 = lerp(u, grad3(this.hab1, xf, yf - 1.0, zf - 1.0), grad3(this.hbb1, xf - 1.0, yf - 1.0, zf - 1.0));
			double y2 = lerp(v, x1, x2);
			return lerp(w, y1, y2);
		}
	}

	/** {@link #fbm2} at a fixed time, for many points (see {@link Plane}). Not thread-safe: one per thread. */
	public final class Fbm {
		private final Plane[] octaves;

		Fbm(double time, int octaves) {
			this.octaves = new Plane[octaves];
			double freq = 1.0;
			for (int i = 0; i < octaves; i++) {
				this.octaves[i] = new Plane(time * freq);
				freq *= 2.03;
			}
		}

		/** The same as {@code fbm2(x, z, time, octaves)}. */
		public double at(double x, double z) {
			double sum = 0.0;
			double amp = 1.0;
			double norm = 0.0;
			double freq = 1.0;
			for (Plane octave : this.octaves) {
				sum += amp * octave.noise(x * freq, z * freq);
				norm += amp;
				amp *= 0.5;
				freq *= 2.03;
			}

			return sum / norm;
		}
	}

	public Fbm fbm(double time, int octaves) {
		return new Fbm(time, octaves);
	}

	/** Fractal sum of 2D noise; the third coordinate slides the pattern through time. */
	public double fbm2(double x, double z, double time, int octaves) {
		double sum = 0.0;
		double amp = 1.0;
		double norm = 0.0;
		double freq = 1.0;
		for (int i = 0; i < octaves; i++) {
			sum += amp * this.noise3(x * freq, time * freq, z * freq);
			norm += amp;
			amp *= 0.5;
			freq *= 2.03;
		}

		return sum / norm;
	}
}
