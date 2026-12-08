package dev.nimbusclouds.client.cloud;

import dev.nimbusclouds.client.terrain.TerrainContext;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;

/**
 * Turns the cloud field into a list of visible voxel faces, with lighting baked in.
 *
 * <p>Each face is 8 signed bytes, read by the vertex shader from a texel buffer:
 * <pre>
 *  bytes 0-1: x  (little-endian int16, cell relative to the mesh centre)
 *  bytes 2-3: z
 *  byte 4:    y | inside << 6           (y: layer, 0..61)
 *  byte 5:    dir | storm << 3          (dir: vanilla 3D data value)
 *  byte 6:    ao | skyOcclusion << 4    (ao: 0..8 filled cells around the face; sky: 0..15 cells above)
 *  byte 7:    sunlight                  (0..15, how much light reaches the face through the cloud)
 * </pre>
 * Faces are written column by column from the centre outwards, so nearer clouds are drawn
 * first, which keeps the classic (non-OIT) transparency path looking right.
 */
public final class CloudMesher {
	public static final int BYTES_PER_FACE = 8;
	public static final int MAX_RADIUS = 640;

	private static final int DIR_DOWN = 0;
	private static final int DIR_UP = 1;
	private static final int DIR_NORTH = 2;
	private static final int DIR_SOUTH = 3;
	private static final int DIR_WEST = 4;
	private static final int DIR_EAST = 5;
	private static final int[] DIR_X = {0, 0, 0, 0, -1, 1};
	private static final int[] DIR_Y = {-1, 1, 0, 0, 0, 0};
	private static final int[] DIR_Z = {0, 0, -1, 1, 0, 0};
	private static final int SUN_STEPS = 14;
	/** Face flags (bits 5-6 of the direction byte): voxels fading in or out over one shape step. */
	private static final int APPEARING = 1 << 5;
	private static final int VANISHING = 2 << 5;
	/** How a face is shaded over a shape step (see {@link #emitFlagged}). */
	private static final int SHADE_NEW = 0;
	private static final int SHADE_OLD = 1;
	private static final int SHADE_BLEND = 2;
	private static final int CHUNK = 2048;

	/** Leaves cores for the game itself; the mesher is background work. */
	private static final ForkJoinPool POOL = new ForkJoinPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 2), pool -> {
		var thread = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
		thread.setName("Nimbus Clouds worker " + thread.getPoolIndex());
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	}, null, false);

	private static int cachedRingRadius = -1;
	private static int[] cachedRing = new int[0];

	private CloudMesher() {
	}

	/**
	 * @param faces      face data, followed by the flow grid's velocities at {@code flowOffset}
	 * @param flow       local wind around this mesh, or null when the wind is uniform
	 * @param flowOffset byte offset of the flow grid in {@code faces}
	 * @param byteLength bytes of {@code faces} to upload
	 */
	public record Mesh(
		CloudShape shape, int centerX, int centerZ, int radius, int innerRadius, byte[] faces, int faceCount, FlowGrid flow, int flowOffset,
		int byteLength, TerrainContext terrain, long[] masks, byte[] storms, int fadingFaces
	) {
		/** Storm level of a column, 0..3, relative to the mesh centre (0 outside the mesh). */
		public int storm(int dx, int dz) {
			int size = 2 * this.radius + 3;
			int x = dx + this.radius + 1;
			int z = dz + this.radius + 1;
			return x < 0 || z < 0 || x >= size || z >= size ? 0 : this.storms[x + z * size];
		}

		/** Whether this mesh sampled a column (relative to its centre): inside its circle and outside its hole. */
		public boolean covers(int dx, int dz) {
			int d2 = dx * dx + dz * dz;
			return d2 <= this.radius * this.radius && d2 >= this.innerRadius * this.innerRadius;
		}

		/** The filled layers of a column, relative to the mesh centre (0 outside the mesh). */
		public long column(int dx, int dz) {
			int size = 2 * this.radius + 3;
			int x = dx + this.radius + 1;
			int z = dz + this.radius + 1;
			return x < 0 || z < 0 || x >= size || z >= size ? 0L : this.masks[x + z * size];
		}
	}

	/** Column offsets inside the circle, packed as (dx, dz) shorts, sorted by distance from the centre. */
	private static synchronized int[] ring(int radius) {
		if (radius != cachedRingRadius) {
			int r2 = radius * radius;
			int[] cells = new int[(2 * radius + 1) * (2 * radius + 1)];
			int n = 0;
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dx = -radius; dx <= radius; dx++) {
					if (dx * dx + dz * dz <= r2) {
						cells[n++] = (dx & 0xFFFF) | (dz << 16);
					}
				}
			}

			cachedRing = Arrays.stream(cells, 0, n).boxed().sorted(Comparator.comparingInt(c -> {
				int dx = (short) (c & 0xFFFF);
				int dz = c >> 16;
				return dx * dx + dz * dz;
			})).mapToInt(Integer::intValue).toArray();
			cachedRingRadius = radius;
		}

		return cachedRing;
	}

	/** The filled voxels around the mesh centre, with a border of one column. */
	private static final class Grid {
		final int radius;
		final int size;
		final int offset;
		final long[] masks;
		final byte[] storms;
		/** The previous shape step's voxels, moved to where the wind has carried them; null: no fade. */
		long[] previous;

		Grid(int radius) {
			this.radius = radius;
			this.size = 2 * radius + 3;
			this.offset = radius + 1;
			this.masks = new long[this.size * this.size];
			this.storms = new byte[this.size * this.size];
		}

		int index(int dx, int dz) {
			return (dx + this.offset) + (dz + this.offset) * this.size;
		}

		boolean filled(int dx, int y, int dz) {
			return this.filled(this.masks, dx, y, dz);
		}

		/** Like {@link #filled(int, int, int)} in another set of voxels of this grid (the previous step's). */
		boolean filled(long[] voxels, int dx, int y, int dz) {
			if (y < 0 || y >= 63) {
				return false;
			}

			int x = dx + this.offset;
			int z = dz + this.offset;
			if (x < 0 || z < 0 || x >= this.size || z >= this.size) {
				return false;
			}

			return (voxels[x + z * this.size] >>> y & 1L) != 0L;
		}
	}

	/**
	 * @param terrain terrain snapshot to fit the clouds around, or null
	 */
	public static Mesh build(CloudShape shape, int centerX, int centerZ, int radius, TerrainContext terrain) {
		return build(shape, centerX, centerZ, radius, 0, terrain);
	}

	/**
	 * @param innerRadius columns closer than this (in cells) are left out: a distant, coarse mesh
	 *                    leaves a hole where the detailed one is
	 */
	public static Mesh build(CloudShape shape, int centerX, int centerZ, int radius, int innerRadius, TerrainContext terrain) {
		return build(shape, centerX, centerZ, radius, innerRadius, terrain, null);
	}

	/**
	 * @param fadeFrom the mesh of the previous shape step, or null: voxels that the new shape adds fade
	 *                 in over the step and those it takes away fade out, instead of popping
	 */
	public static Mesh build(
		CloudShape shape, int centerX, int centerZ, int radius, int innerRadius, TerrainContext terrain, Mesh fadeFrom
	) {
		final int r = Math.max(1, Math.min(MAX_RADIUS, radius));
		final int inner = Math.max(0, Math.min(r - 1, innerRadius));
		// Columns just inside the hole are still sampled: the faces at its edge need their neighbours.
		final int skip2 = inner > 1 ? (inner - 1) * (inner - 1) : 0;
		final int inner2 = inner * inner;
		CloudField field = new CloudField(shape);
		FlowGrid flow = shape.hasWind()
			? FlowGrid.build(new WindField(shape.seed(), shape.windVariation(), shape.convergence()), shape, centerX, centerZ, r)
			: null;
		Grid grid = new Grid(r);
		int r2 = (r + 1) * (r + 1);
		POOL.submit(() -> IntStream.rangeClosed(-r - 1, r + 1).parallel().forEach(dz -> {
			double[] scratch = new double[CloudField.SCRATCH];
			for (int dx = -r - 1; dx <= r + 1; dx++) {
				int d2 = dx * dx + dz * dz;
				if (d2 <= r2 && d2 >= skip2) {
					int i = grid.index(dx, dz);
					grid.masks[i] = field.column(centerX + dx, centerZ + dz, grid.storms, i, flow, centerX, centerZ, terrain, scratch);
				}
			}
		})).join();

		if (fadeFrom != null) {
			grid.previous = previousVoxels(grid, fadeFrom, shape, centerX, centerZ, r, skip2);
		}

		// Sunlight marches through the voxel grid in voxel units, so scale the vertical step.
		float lx = shape.lightX();
		float ly = shape.lightY() * shape.cellWidth() / (float) shape.cellHeight();
		float lz = shape.lightZ();
		float len = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
		float[] light = len < 1.0E-4F ? new float[]{0.0F, 1.0F, 0.0F} : new float[]{lx / len, ly / len, lz / len};

		int[] ring = ring(r);
		int chunks = (ring.length + CHUNK - 1) / CHUNK;
		FaceWriter[] parts = new FaceWriter[chunks];
		FaceWriter[] fadingParts = new FaceWriter[chunks];
		POOL.submit(() -> IntStream.range(0, chunks).parallel().forEach(c -> {
			FaceWriter out = new FaceWriter(16 * 1024);
			FaceWriter fading = new FaceWriter(grid.previous == null ? BYTES_PER_FACE : 4 * 1024);
			int end = Math.min(ring.length, (c + 1) * CHUNK);
			for (int k = c * CHUNK; k < end; k++) {
				int packed = ring[k];
				int dx = (short) (packed & 0xFFFF);
				int dz = packed >> 16;
				if (dx * dx + dz * dz < inner2) {
					continue;
				}

				emitColumn(grid, out, fading, (short) (packed & 0xFFFF), packed >> 16, light);
			}

			parts[c] = out;
			fadingParts[c] = fading;
		})).join();

		// Faces fading in or out come last: they are drawn after the others and write no depth, or a
		// faint one in front would hide the solid cloud behind it.
		int total = 0;
		int fadingTotal = 0;
		for (int c = 0; c < chunks; c++) {
			total += parts[c].count + fadingParts[c].count;
			fadingTotal += fadingParts[c].count;
		}

		int flowOffset = total * BYTES_PER_FACE;
		int byteLength = flowOffset + (flow == null ? 0 : flow.byteLength());
		byte[] faces = new byte[Math.max(BYTES_PER_FACE, byteLength)];
		int pos = 0;
		for (FaceWriter part : parts) {
			System.arraycopy(part.data, 0, faces, pos, part.count * BYTES_PER_FACE);
			pos += part.count * BYTES_PER_FACE;
		}

		for (FaceWriter part : fadingParts) {
			System.arraycopy(part.data, 0, faces, pos, part.count * BYTES_PER_FACE);
			pos += part.count * BYTES_PER_FACE;
		}

		if (flow != null) {
			flow.writeBytes(faces, flowOffset);
		}

		return new Mesh(shape, centerX, centerZ, r, inner, faces, total, flow, flowOffset, byteLength, terrain, grid.masks, grid.storms, fadingTotal);
	}

	/**
	 * The previous step's voxels for each column of the new grid. Over a step the local wind carries
	 * each voxel from column c - v * step to c (the new mesh starts where the old one ended), so the
	 * old column is looked up upstream. Columns the old mesh did not cover count as unchanged.
	 */
	private static long[] previousVoxels(Grid grid, Mesh old, CloudShape shape, int centerX, int centerZ, int r, int skip2) {
		long[] previous = new long[grid.masks.length];
		double cellsPerStep = FlowGrid.STEP_SECONDS / shape.cellWidth();
		int r2 = (r + 1) * (r + 1);
		POOL.submit(() -> IntStream.rangeClosed(-r - 1, r + 1).parallel().forEach(dz -> {
			double[] sample = new double[5];
			for (int dx = -r - 1; dx <= r + 1; dx++) {
				int d2 = dx * dx + dz * dz;
				if (d2 > r2 || d2 < skip2) {
					continue;
				}

				int i = grid.index(dx, dz);
				int ox = centerX + dx - old.centerX();
				int oz = centerZ + dz - old.centerZ();
				if (old.flow() != null) {
					old.flow().sample(ox + 0.5, oz + 0.5, sample);
					ox -= (int) Math.round(sample[2] * cellsPerStep);
					oz -= (int) Math.round(sample[3] * cellsPerStep);
				}

				previous[i] = old.covers(ox, oz) ? old.column(ox, oz) : grid.masks[i];
			}
		})).join();
		return previous;
	}

	private static void emitColumn(Grid grid, FaceWriter out, FaceWriter fading, int dx, int dz, float[] light) {
		int i = grid.index(dx, dz);
		long m = grid.masks[i];
		long p = grid.previous == null ? m : grid.previous[i];
		if ((m | p) == 0L) {
			return;
		}

		int storm = grid.storms[i];
		long[] masks = grid.masks;
		int size = grid.size;
		if (m == p && grid.previous == null) {
			emit(grid, out, m, m & ~(m >>> 1), dx, dz, DIR_UP, storm, light);
			emit(grid, out, m, m & ~(m << 1), dx, dz, DIR_DOWN, storm, light);
			emit(grid, out, m, m & ~masks[i - size], dx, dz, DIR_NORTH, storm, light);
			emit(grid, out, m, m & ~masks[i + size], dx, dz, DIR_SOUTH, storm, light);
			emit(grid, out, m, m & ~masks[i - 1], dx, dz, DIR_WEST, storm, light);
			emit(grid, out, m, m & ~masks[i + 1], dx, dz, DIR_EAST, storm, light);
			return;
		}

		// Voxels in both steps are solid; new ones fade in, removed ones fade out. Each set shows the
		// outside of its own shape (a solid voxel also towards fading neighbours), so where a column
		// shifts by one cell, the fading ones never leave a hole through the cloud.
		long[] previous = grid.previous;
		long stable = m & p;
		long appearing = m & ~p;
		long vanishing = p & ~m;
		int[] neighbours = {i - size, i + size, i - 1, i + 1};
		int[] dirs = {DIR_NORTH, DIR_SOUTH, DIR_WEST, DIR_EAST};
		int stormBits = storm << 3;
		if (stable != 0L) {
			emitFlagged(grid, out, p, stable & ~(stable >>> 1), dx, dz, DIR_UP, stormBits, light, SHADE_BLEND);
			emitFlagged(grid, out, p, stable & ~(stable << 1), dx, dz, DIR_DOWN, stormBits, light, SHADE_BLEND);
			for (int k = 0; k < 4; k++) {
				int n = neighbours[k];
				emitFlagged(grid, out, p, stable & ~(masks[n] & previous[n]), dx, dz, dirs[k], stormBits, light, SHADE_BLEND);
			}
		}

		if (appearing != 0L) {
			int flags = stormBits | APPEARING;
			emitFlagged(grid, fading, m, appearing & ~(m >>> 1), dx, dz, DIR_UP, flags, light, SHADE_NEW);
			emitFlagged(grid, fading, m, appearing & ~(m << 1), dx, dz, DIR_DOWN, flags, light, SHADE_NEW);
			for (int k = 0; k < 4; k++) {
				emitFlagged(grid, fading, m, appearing & ~masks[neighbours[k]], dx, dz, dirs[k], flags, light, SHADE_NEW);
			}
		}

		if (vanishing != 0L) {
			int flags = stormBits | VANISHING;
			emitFlagged(grid, fading, p, vanishing & ~(p >>> 1), dx, dz, DIR_UP, flags, light, SHADE_OLD);
			emitFlagged(grid, fading, p, vanishing & ~(p << 1), dx, dz, DIR_DOWN, flags, light, SHADE_OLD);
			for (int k = 0; k < 4; k++) {
				emitFlagged(grid, fading, p, vanishing & ~previous[neighbours[k]], dx, dz, dirs[k], flags, light, SHADE_OLD);
			}
		}
	}

	private static void emit(Grid grid, FaceWriter out, long column, long faces, int dx, int dz, int dir, int storm, float[] light) {
		emitFlagged(grid, out, column, faces, dx, dz, dir, storm << 3, light, SHADE_NEW);
	}

	/**
	 * @param column the voxels the face is shaded against: the previous step's, unless {@code shade} is {@link #SHADE_NEW}
	 * @param flags  storm level (bits 3-4) and fade flags (bits 5-6), already in place
	 * @param shade  sunlight is stored twice (low nibble: with the new voxels, high: with the previous
	 *               step's) and blended over the step, so the shading morphs with the shape. Solid faces
	 *               blend; fading-out ones keep the old light, fading-in ones the new
	 */
	private static void emitFlagged(
		Grid grid, FaceWriter out, long column, long faces, int dx, int dz, int dir, int flags, float[] light, int shade
	) {
		long[] occlusion = shade == SHADE_NEW || grid.previous == null ? grid.masks : grid.previous;
		while (faces != 0L) {
			int y = Long.numberOfTrailingZeros(faces);
			faces &= faces - 1L;
			int sky = Math.min(15, Long.bitCount(column >>> (y + 1)));
			int ao = ambientOcclusion(grid, occlusion, dx, y, dz, dir);
			int sunOld = sunlight(grid, occlusion, dx, y, dz, dir, light);
			int sunNew = shade == SHADE_BLEND ? sunlight(grid, grid.masks, dx, y, dz, dir, light) : sunOld;
			out.put(dx, y, dz, 0, dir | flags, ao | sky << 4, sunNew | sunOld << 4);
		}
	}

	/** How many of the 8 cells around the empty cell in front of the face are filled: hollows look darker. */
	private static int ambientOcclusion(Grid grid, long[] voxels, int x, int y, int z, int dir) {
		int fx = x + DIR_X[dir];
		int fy = y + DIR_Y[dir];
		int fz = z + DIR_Z[dir];
		int count = 0;
		for (int a = -1; a <= 1; a++) {
			for (int b = -1; b <= 1; b++) {
				if (a == 0 && b == 0) {
					continue;
				}

				boolean filled = switch (dir) {
					case DIR_DOWN, DIR_UP -> grid.filled(voxels, fx + a, fy, fz + b);
					case DIR_NORTH, DIR_SOUTH -> grid.filled(voxels, fx + a, fy + b, fz);
					default -> grid.filled(voxels, fx, fy + a, fz + b);
				};
				if (filled) {
					count++;
				}
			}
		}

		return count;
	}

	/** Marches from the face towards the sun and counts the cloud in the way: 15 = fully lit. */
	private static int sunlight(Grid grid, long[] voxels, int x, int y, int z, int dir, float[] light) {
		float px = x + 0.5F + DIR_X[dir] * 0.5F;
		float py = y + 0.5F + DIR_Y[dir] * 0.5F;
		float pz = z + 0.5F + DIR_Z[dir] * 0.5F;
		float density = 0.0F;
		for (int step = 1; step <= SUN_STEPS; step++) {
			int sx = (int) Math.floor(px + light[0] * step);
			int sy = (int) Math.floor(py + light[1] * step);
			int sz = (int) Math.floor(pz + light[2] * step);
			if (sy >= 62) {
				break;
			}

			if (grid.filled(voxels, sx, sy, sz)) {
				// Cloud close to the face blocks more light than cloud far along the ray.
				density += 1.0F - step / (SUN_STEPS + 4.0F);
			}
		}

		return Math.round(15.0F * (float) Math.exp(-density * 0.55F));
	}

	/**
	 * Faces seen from inside the cloud: when the camera is inside or right next to filled voxels,
	 * their faces are drawn inverted so the cloud does not vanish around the player.
	 */
	public static FaceWriter insideFaces(Mesh mesh, int camX, int camY, int camZ) {
		FaceWriter out = new FaceWriter(6 * 27 * BYTES_PER_FACE);
		if (camY < -1 || camY > mesh.shape().layers()) {
			return out;
		}

		CloudField field = new CloudField(mesh.shape());
		byte[] storm = new byte[1];
		double[] scratch = new double[CloudField.SCRATCH];
		for (int dz = -1; dz <= 1; dz++) {
			for (int dx = -1; dx <= 1; dx++) {
				int x = camX + dx;
				int z = camZ + dz;
				long column = field.column(mesh.centerX() + x, mesh.centerZ() + z, storm, 0, mesh.flow(), mesh.centerX(), mesh.centerZ(), mesh.terrain(), scratch);
				if (dx == 0 && dz == 0 && camY >= 0 && camY < mesh.shape().layers() && (column >>> camY & 1L) != 0L) {
					out.cameraInside = true;
				}

				for (int y = Math.max(0, camY - 1); y <= Math.min(mesh.shape().layers() - 1, camY + 1); y++) {
					if ((column >>> y & 1L) != 0L) {
						for (int dir = 0; dir < 6; dir++) {
							out.put(x, y, z, 1, dir | storm[0] << 3, 8, 6 | 6 << 4);
						}
					}
				}
			}
		}

		return out;
	}

	public static final class FaceWriter {
		public byte[] data;
		public int count;
		/** For {@link #insideFaces}: the camera's own voxel is cloud. */
		public boolean cameraInside;

		FaceWriter(int initialBytes) {
			this.data = new byte[Math.max(BYTES_PER_FACE, initialBytes)];
		}

		void put(int x, int y, int z, int inside, int dirAndStorm, int occlusion, int sun) {
			int pos = this.count * BYTES_PER_FACE;
			if (pos + BYTES_PER_FACE > this.data.length) {
				this.data = Arrays.copyOf(this.data, this.data.length * 2);
			}

			byte[] d = this.data;
			d[pos] = (byte) x;
			d[pos + 1] = (byte) (x >> 8);
			d[pos + 2] = (byte) z;
			d[pos + 3] = (byte) (z >> 8);
			d[pos + 4] = (byte) (y | inside << 6);
			d[pos + 5] = (byte) dirAndStorm;
			d[pos + 6] = (byte) occlusion;
			d[pos + 7] = (byte) sun;
			this.count++;
		}
	}
}
