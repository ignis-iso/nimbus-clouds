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

	private static double grad3(int hash, double x, double y, double z) {
		int h = hash & 15;
		double u = h < 8 ? x : y;
		double v = h < 4 ? y : (h == 12 || h == 14 ? x : z);
		return ((h & 1) == 0 ? u : -u) + ((h & 2) == 0 ? v : -v);
	}

	public double noise2(double x, double y) {
		int xi = (int) Math.floor(x);
		int yi = (int) Math.floor(y);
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
		int xi = (int) Math.floor(x);
		int yi = (int) Math.floor(y);
		int zi = (int) Math.floor(z);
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
