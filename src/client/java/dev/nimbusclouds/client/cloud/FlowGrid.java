package dev.nimbusclouds.client.cloud;

/**
 * The wind field sampled on a coarse grid around one mesh, in cloud space. Immutable.
 *
 * <p>The mesher uses it to look clouds up at their displaced position and to grow clouds where
 * the air converges. The renderer appends its velocities to the face buffer so the vertex shader
 * can keep moving each column with its local wind between two rebuilds.
 */
public final class FlowGrid {
	/** The wind pattern is sampled once per step; meshes are rebuilt at every step. */
	public static final double STEP_SECONDS = 10.0;
	/** Node spacing, in cells. */
	public static final int SPACING = 16;
	/** Velocity unit in the GPU copy: 1/16 block per second, as int8 (about ±7.9 blocks/s). */
	private static final double VELOCITY_SCALE = 16.0;

	/** Position of node (0, 0), in cells relative to the mesh centre. */
	private final int origin;
	private final int side;
	private final double[] dx;
	private final double[] dz;
	private final double[] vx;
	private final double[] vz;
	private final double[] jacobian;
	private final double maxSpeed;

	private FlowGrid(int origin, int side, double[] dx, double[] dz, double[] vx, double[] vz, double[] jacobian) {
		this.origin = origin;
		this.side = side;
		this.dx = dx;
		this.dz = dz;
		this.vx = vx;
		this.vz = vz;
		this.jacobian = jacobian;
		double max = 0.0;
		for (int k = 0; k < vx.length; k++) {
			max = Math.max(max, Math.hypot(vx[k], vz[k]));
		}

		this.maxSpeed = max;
	}

	/** Fastest local wind on the grid, in blocks per second. */
	public double maxSpeed() {
		return this.maxSpeed;
	}

	public static FlowGrid build(WindField wind, CloudShape shape, int centerX, int centerZ, int radius) {
		int side = 2 * ((radius + 2 + SPACING - 1) / SPACING) + 2;
		int origin = -(side / 2) * SPACING;
		int n = side * side;
		double[] dx = new double[n];
		double[] dz = new double[n];
		double[] vx = new double[n];
		double[] vz = new double[n];
		double[] sample = new double[4];
		double[] next = new double[4];
		for (int j = 0; j < side; j++) {
			for (int i = 0; i < side; i++) {
				double bx = (centerX + origin + i * SPACING) * (double) shape.cellWidth();
				double bz = (centerZ + origin + j * SPACING) * (double) shape.cellWidth();
				wind.sample(bx, bz, shape.windTime(), sample);
				wind.sample(bx, bz, shape.windTime() + STEP_SECONDS, next);
				int k = i + j * side;
				dx[k] = sample[0];
				dz[k] = sample[1];
				// Not the instantaneous wind: the average one until the next step. Where air converges the
				// displacement levels off, so straight-line motion at the instantaneous speed would overshoot,
				// and the next mesh would pull the clouds back. This way it ends where the next mesh begins.
				vx[k] = (next[0] - sample[0]) / STEP_SECONDS;
				vz[k] = (next[1] - sample[1]) / STEP_SECONDS;
			}
		}

		// J = det(I - grad D): above 1 the air is being compressed (clouds pile up), below 1 it spreads out.
		double step = SPACING * (double) shape.cellWidth();
		double[] jacobian = new double[n];
		for (int j = 0; j < side; j++) {
			for (int i = 0; i < side; i++) {
				int il = Math.max(0, i - 1);
				int ir = Math.min(side - 1, i + 1);
				int jl = Math.max(0, j - 1);
				int jr = Math.min(side - 1, j + 1);
				double ddxdx = (dx[ir + j * side] - dx[il + j * side]) / ((ir - il) * step);
				double ddzdz = (dz[i + jr * side] - dz[i + jl * side]) / ((jr - jl) * step);
				double ddxdz = (dx[i + jr * side] - dx[i + jl * side]) / ((jr - jl) * step);
				double ddzdx = (dz[ir + j * side] - dz[il + j * side]) / ((ir - il) * step);
				jacobian[i + j * side] = (1.0 - ddxdx) * (1.0 - ddzdz) - ddxdz * ddzdx;
			}
		}

		return new FlowGrid(origin, side, dx, dz, vx, vz, jacobian);
	}

	public int origin() {
		return this.origin;
	}

	public int side() {
		return this.side;
	}

	public int byteLength() {
		return this.side * this.side * 2;
	}

	/**
	 * Bilinear sample at a position in cells relative to the mesh centre.
	 *
	 * @param out receives {displacementX, displacementZ, velocityX, velocityZ, jacobian}
	 */
	public void sample(double cellX, double cellZ, double[] out) {
		double gx = (cellX - this.origin) / SPACING;
		double gz = (cellZ - this.origin) / SPACING;
		int i = Math.max(0, Math.min(this.side - 2, (int) Math.floor(gx)));
		int j = Math.max(0, Math.min(this.side - 2, (int) Math.floor(gz)));
		double fx = Math.max(0.0, Math.min(1.0, gx - i));
		double fz = Math.max(0.0, Math.min(1.0, gz - j));
		int k00 = i + j * this.side;
		int k10 = k00 + 1;
		int k01 = k00 + this.side;
		int k11 = k01 + 1;
		out[0] = bilinear(this.dx, k00, k10, k01, k11, fx, fz);
		out[1] = bilinear(this.dz, k00, k10, k01, k11, fx, fz);
		out[2] = bilinear(this.vx, k00, k10, k01, k11, fx, fz);
		out[3] = bilinear(this.vz, k00, k10, k01, k11, fx, fz);
		out[4] = bilinear(this.jacobian, k00, k10, k01, k11, fx, fz);
	}

	private static double bilinear(double[] v, int k00, int k10, int k01, int k11, double fx, double fz) {
		double a = v[k00] + (v[k10] - v[k00]) * fx;
		double b = v[k01] + (v[k11] - v[k01]) * fx;
		return a + (b - a) * fz;
	}

	/** Speed and compression range over the grid, for debugging. */
	public String stats() {
		double minSpeed = Double.MAX_VALUE, maxSpeed = 0.0, minJ = Double.MAX_VALUE, maxJ = -Double.MAX_VALUE, maxDisp = 0.0;
		double minAngle = Double.MAX_VALUE, maxAngle = -Double.MAX_VALUE;
		for (int k = 0; k < this.vx.length; k++) {
			double speed = Math.hypot(this.vx[k], this.vz[k]);
			minSpeed = Math.min(minSpeed, speed);
			maxSpeed = Math.max(maxSpeed, speed);
			minJ = Math.min(minJ, this.jacobian[k]);
			maxJ = Math.max(maxJ, this.jacobian[k]);
			maxDisp = Math.max(maxDisp, Math.hypot(this.dx[k], this.dz[k]));
			double angle = Math.toDegrees(Math.atan2(this.vz[k], this.vx[k]));
			minAngle = Math.min(minAngle, angle);
			maxAngle = Math.max(maxAngle, angle);
		}

		return String.format(java.util.Locale.ROOT, "localWind=%.2f..%.2f b/s dir=%.0f..%.0f deg J=%.3f..%.3f maxDisp=%.0f",
			minSpeed, maxSpeed, minAngle, maxAngle, minJ, maxJ, maxDisp);
	}

	/** Packs the velocities as signed bytes (vx, vz per node, row by row) for the vertex shader. */
	public void writeBytes(byte[] dst, int offset) {
		for (int k = 0; k < this.side * this.side; k++) {
			dst[offset + 2 * k] = toByte(this.vx[k]);
			dst[offset + 2 * k + 1] = toByte(this.vz[k]);
		}
	}

	private static byte toByte(double velocity) {
		return (byte) Math.max(-127, Math.min(127, Math.round(velocity * VELOCITY_SCALE)));
	}
}
