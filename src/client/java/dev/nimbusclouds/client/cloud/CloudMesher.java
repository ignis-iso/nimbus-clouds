package dev.nimbusclouds.client.cloud;

import dev.nimbusclouds.client.climate.Aridity;
import dev.nimbusclouds.client.terrain.TerrainContext;
import java.util.Arrays;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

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
 * Faces are grouped so the renderer can skip what the camera cannot see (see {@link Mesh#rangeStart}):
 * solid faces, then fading ones; within each, by angular sector around the centre (and a disc in
 * the middle), then by direction, then by their position along the direction's axis. The sort is
 * stable and faces are written from the centre outwards, so among equal keys nearer clouds still
 * come first, which keeps the classic (non-OIT) transparency path looking right.
 */
public final class CloudMesher {
	public static final int BYTES_PER_FACE = 8;
	/** Angular slices of the ring, culled one by one when outside the view. */
	public static final int SECTORS = 16;
	/** Face groups per part (solid, fading): the sectors and the middle disc, each in 6 directions. */
	private static final int GROUPS = (SECTORS + 1) * 6;
	/** Columns store how stormy they are in this many steps; faces carry it in 4 (2 bits). */
	public static final int STORM_FINE = 60;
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
	 * @param stormOffset byte offset in {@code faces} of the storm darkening at every corner of the
	 *                    columns, smoothed (see {@link #stormCorners}); -1 when nothing is stormy
	 * @param settleOffset byte offset in {@code faces} of where each corner of the columns stood at the
	 *                     end of the previous mesh (see {@link #settleCorners}); -1 without a previous mesh
	 */
	public record Mesh(
		CloudShape shape, int centerX, int centerZ, int radius, int innerRadius, byte[] faces, int faceCount, FlowGrid flow, int flowOffset,
		int byteLength, TerrainContext terrain, Aridity aridity, long[] masks, byte[] storms, int fadingFaces, int stormOffset, int settleOffset, int[] groupStarts,
		int keySpan, int discRadius, long @Nullable [] previous
	) {
		/**
		 * Index of the first face of a group at or after a position along its axis. Within a group
		 * (part, sector, direction), faces are sorted by y for up and down faces, z for north and south,
		 * x for west and east; {@code coord} is that position in {@link #axisCoord} units, 0..keySpan.
		 *
		 * @param part   0 solid, 1 fading
		 * @param sector 0..SECTORS-1, or SECTORS for the disc around the centre
		 */
		public int rangeStart(int part, int sector, int dir, int coord) {
			int c = Math.max(0, Math.min(this.keySpan, coord));
			int group = (part * (SECTORS + 1) + sector) * 6 + dir;
			return c == this.keySpan ? this.groupStarts[(group + 1) * this.keySpan] : this.groupStarts[group * this.keySpan + c];
		}

		/** A layer (y) or a column offset (x or z) as a coordinate for {@link #rangeStart}. */
		public int axisCoord(int dir, int value) {
			return dir < 2 ? value : value + this.radius + 1;
		}

		/** Storm level of a column, 0..3, relative to the mesh centre (0 outside the mesh). */
		public int storm(int dx, int dz) {
			int size = 2 * this.radius + 3;
			int x = dx + this.radius + 1;
			int z = dz + this.radius + 1;
			return x < 0 || z < 0 || x >= size || z >= size ? 0 : stormLevel(this.storms[x + z * size]);
		}

		/** Corners per side of the grids at {@link #stormOffset} and {@link #settleOffset}. */
		public int stormSide() {
			return 2 * this.radius + 4;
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

		/**
		 * The previous shape step's layers of a column, where the wind had carried them (0 outside the
		 * mesh): over the step, voxels only there shrink away and voxels only in {@link #column} grow in.
		 * The same as {@link #column} when the mesh does not fade from a previous one.
		 */
		public long previousColumn(int dx, int dz) {
			if (this.previous == null) {
				return this.column(dx, dz);
			}

			int size = 2 * this.radius + 3;
			int x = dx + this.radius + 1;
			int z = dz + this.radius + 1;
			return x < 0 || z < 0 || x >= size || z >= size ? 0L : this.previous[x + z * size];
		}

		/**
		 * How far a voxel that comes or goes over the step has grown, 0..1, at {@code morph} (0..1 of the
		 * step): the same as the cloud shader's, so whatever follows the voxels (the shadows) changes with
		 * them. Cells relative to the mesh centre.
		 */
		public static float grown(boolean appearing, int dx, int y, int dz, int centerX, int centerZ, float morph) {
			int hx = (dx + centerX) * 13 + 5;
			int hy = y * 13 + 11;
			int hz = (dz + centerZ) * 13 + 3;
			int h = hx * 374761393 + hy * 668265263 + hz * 2147483647;
			h = (h ^ (h >> 13)) * 1274126177;
			float start = 0.55F * ((h & 1023) / 1023.0F);
			float t = Math.max(0.0F, Math.min(1.0F, (morph - start) / 0.45F));
			float g = t * t * (3.0F - 2.0F * t);
			return appearing ? g : 1.0F - g;
		}
	}

	/** A column's storm value (0..{@link #STORM_FINE}) as a level 0..3. */
	static int stormLevel(int fine) {
		return (fine * 3 + STORM_FINE / 2) / STORM_FINE;
	}

	/**
	 * Storm darkening at every corner of the grid's columns, averaged over the 4×4 columns around it:
	 * the vertex shader blends it across each face, so the dark base of a storm cell fades smoothly into
	 * the clouds around it instead of stepping column by column. Corner (u, v) is the corner between
	 * columns u - 1 and u of the grid, so the grid has one more corner than columns on each side.
	 */
	private static byte[] stormCorners(Grid grid) {
		int n = grid.size;
		int side = n + 1;
		int[] rows = new int[side * n];
		for (int z = 0; z < n; z++) {
			for (int u = 0; u < side; u++) {
				int sum = 0;
				for (int x = u - 2; x <= u + 1; x++) {
					sum += grid.storms[Math.max(0, Math.min(n - 1, x)) + z * n];
				}

				rows[u + z * side] = sum;
			}
		}

		byte[] corners = new byte[side * side];
		for (int v = 0; v < side; v++) {
			for (int u = 0; u < side; u++) {
				int sum = 0;
				for (int z = v - 2; z <= v + 1; z++) {
					sum += rows[u + Math.max(0, Math.min(n - 1, z)) * side];
				}

				corners[u + v * side] = (byte) ((sum + 8) / 16);
			}
		}

		return corners;
	}

	/** Radius in columns of the middle disc, which is not split into sectors (it is almost always in view). */
	/** Rounds a byte length up to whole four-byte texels (see the shader's CloudFaces). */
	public static int align4(int bytes) {
		return (bytes + 3) & ~3;
	}

	private static int discRadius(int radius) {
		return Math.max(16, radius / 8);
	}

	/**
	 * Sorts the faces in place into groups (see {@link Mesh#rangeStart}) with a stable counting sort.
	 *
	 * @return for every key (group × span + coordinate), the index of its first face, and the face count at the end
	 */
	private static int[] sortFaces(byte[] faces, int count, int r, int span, int disc) {
		int keys = 2 * GROUPS * span;
		int[] starts = new int[keys + 1];
		int[] key = new int[count];
		byte[] sectors = sectorTable();
		int disc2 = disc * disc;
		for (int f = 0; f < count; f++) {
			int o = f * BYTES_PER_FACE;
			int dx = (short) ((faces[o] & 255) | (faces[o + 1] << 8));
			int dz = (short) ((faces[o + 2] & 255) | (faces[o + 3] << 8));
			int y = faces[o + 4] & 63;
			int flags = faces[o + 5];
			int dir = flags & 7;
			int part = (flags & (APPEARING | VANISHING)) != 0 ? 1 : 0;
			int sector = dx * dx + dz * dz < disc2 ? SECTORS : sectors[sectorIndex(dx, dz)];
			int coord = dir < 2 ? y : dir < 4 ? dz + r + 1 : dx + r + 1;
			int k = ((part * (SECTORS + 1) + sector) * 6 + dir) * span + coord;
			key[f] = k;
			starts[k + 1]++;
		}

		for (int k = 0; k < keys; k++) {
			starts[k + 1] += starts[k];
		}

		int[] next = Arrays.copyOf(starts, keys);
		byte[] sorted = new byte[count * BYTES_PER_FACE];
		for (int f = 0; f < count; f++) {
			System.arraycopy(faces, f * BYTES_PER_FACE, sorted, next[key[f]]++ * BYTES_PER_FACE, BYTES_PER_FACE);
		}

		System.arraycopy(sorted, 0, faces, 0, sorted.length);
		return starts;
	}

	/** Side of {@link #SECTOR_TABLE}: every column of the widest mesh, with its border. */
	private static final int SECTOR_SIDE = 2 * MAX_RADIUS + 3;
	/**
	 * Sector of every column of the widest mesh, by angle around the centre: the sector only depends on
	 * the column's offset, so meshes of every radius share it (see {@link #sectorIndex}).
	 */
	private static volatile byte @org.jspecify.annotations.Nullable [] sectorTable;

	private static byte[] sectorTable() {
		byte[] table = sectorTable;
		if (table == null) {
			table = new byte[SECTOR_SIDE * SECTOR_SIDE];
			for (int z = 0; z < SECTOR_SIDE; z++) {
				for (int x = 0; x < SECTOR_SIDE; x++) {
					table[x + z * SECTOR_SIDE] = (byte) sectorOf(x - MAX_RADIUS - 1, z - MAX_RADIUS - 1);
				}
			}

			sectorTable = table;
		}

		return table;
	}

	/** Index of a column offset in {@link #sectorTable()}. */
	private static int sectorIndex(int dx, int dz) {
		return (dx + MAX_RADIUS + 1) + (dz + MAX_RADIUS + 1) * SECTOR_SIDE;
	}

	/** Sector of a column: SECTORS slices of the circle, counter-clockwise from -X. */
	public static int sectorOf(double dx, double dz) {
		double turn = (Math.atan2(dz, dx) + Math.PI) / (2.0 * Math.PI);
		return Math.min(SECTORS - 1, Math.max(0, (int) Math.floor(turn * SECTORS)));
	}

	/**
	 * Column offsets inside the circle, packed as (dx, dz) shorts, sorted by distance from the centre;
	 * columns at the same distance keep their row order. A counting sort on the squared distance: the
	 * levels have different radii and take turns on the worker, so this is often worked out again.
	 */
	private static synchronized int[] ring(int radius) {
		if (radius != cachedRingRadius) {
			int r2 = radius * radius;
			int[] starts = new int[r2 + 2];
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dx = -radius; dx <= radius; dx++) {
					int d2 = dx * dx + dz * dz;
					if (d2 <= r2) {
						starts[d2 + 1]++;
					}
				}
			}

			for (int d = 0; d <= r2; d++) {
				starts[d + 1] += starts[d];
			}

			int[] cells = new int[starts[r2 + 1]];
			for (int dz = -radius; dz <= radius; dz++) {
				for (int dx = -radius; dx <= radius; dx++) {
					int d2 = dx * dx + dz * dz;
					if (d2 <= r2) {
						cells[starts[d2]++] = (dx & 0xFFFF) | (dz << 16);
					}
				}
			}

			cachedRing = cells;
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
		/**
		 * Per column (x, z): how far, in cells, the previous mesh had carried its voxels past the column
		 * they land in (the wind moves them smoothly, the new mesh puts them back on whole cells).
		 */
		float[] settle;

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
		return build(shape, centerX, centerZ, radius, innerRadius, terrain, null, null);
	}

	/**
	 * @param aridity  dry land the clouds thin out over, or null
	 * @param fadeFrom the mesh of the previous shape step, or null: voxels that the new shape adds fade
	 *                 in over the step and those it takes away fade out, instead of popping
	 */
	public static Mesh build(
		CloudShape shape, int centerX, int centerZ, int radius, int innerRadius, TerrainContext terrain, Aridity aridity, Mesh fadeFrom
	) {
		final int r = Math.max(1, Math.min(MAX_RADIUS, radius));
		final int inner = Math.max(0, Math.min(r - 1, innerRadius));
		// Columns just inside the hole are still sampled: the faces at its edge need their neighbours.
		final int skip2 = inner > 1 ? (inner - 1) * (inner - 1) : 0;
		final int inner2 = inner * inner;
		CloudField field = new CloudField(shape, aridity);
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
		boolean stormy = false;
		for (byte storm : grid.storms) {
			if (storm > 0) {
				stormy = true;
				break;
			}
		}

		byte[] stormCorners = stormy ? stormCorners(grid) : null;
		byte[] settleCorners = grid.settle != null ? settleCorners(grid) : null;
		// The shader reads four bytes at a time: every block starts on a multiple of 4, so a pair of
		// bytes (a wind node, a settle offset) is always within one read.
		int stormOffset = stormy ? flowOffset + align4(flow == null ? 0 : flow.byteLength()) : -1;
		int settleOffset = settleCorners == null ? -1 : flowOffset + align4(flow == null ? 0 : flow.byteLength()) + (stormy ? align4(stormCorners.length) : 0);
		int byteLength = align4(flowOffset + align4(flow == null ? 0 : flow.byteLength()) + (stormy ? align4(stormCorners.length) : 0)
			+ (settleCorners == null ? 0 : settleCorners.length));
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

		if (stormy) {
			System.arraycopy(stormCorners, 0, faces, stormOffset, stormCorners.length);
		}

		if (settleCorners != null) {
			System.arraycopy(settleCorners, 0, faces, settleOffset, settleCorners.length);
		}

		int span = Math.max(64, 2 * r + 3);
		int disc = discRadius(r);
		int[] starts = sortFaces(faces, total, r, span, disc);
		return new Mesh(
			shape, centerX, centerZ, r, inner, faces, total, flow, flowOffset, byteLength, terrain, aridity, grid.masks, grid.storms, fadingTotal, stormOffset, settleOffset,
			starts, span, disc, grid.previous
		);
	}

	/**
	 * The previous step's voxels for each column of the new grid. Over a step the local wind carries
	 * each voxel from column c - v * step to c (the new mesh starts where the old one ended), so the
	 * old column is looked up upstream. Columns the old mesh did not cover count as unchanged.
	 */
	private static long[] previousVoxels(Grid grid, Mesh old, CloudShape shape, int centerX, int centerZ, int r, int skip2) {
		long[] previous = new long[grid.masks.length];
		float[] settle = new float[grid.masks.length * 2];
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
				float restX = 0.0F;
				float restZ = 0.0F;
				if (old.flow() != null) {
					old.flow().sample(ox + 0.5, oz + 0.5, sample);
					double cellsX = sample[2] * cellsPerStep;
					double cellsZ = sample[3] * cellsPerStep;
					ox -= (int) Math.round(cellsX);
					oz -= (int) Math.round(cellsZ);
					restX = (float) (cellsX - Math.round(cellsX));
					restZ = (float) (cellsZ - Math.round(cellsZ));
				}

				boolean covered = old.covers(ox, oz);
				previous[i] = covered ? old.column(ox, oz) : grid.masks[i];
				settle[2 * i] = covered ? restX : 0.0F;
				settle[2 * i + 1] = covered ? restZ : 0.0F;
			}
		})).join();
		grid.settle = settle;
		return previous;
	}

	/**
	 * Where the previous mesh had carried each corner of the columns, as an offset from the corner in
	 * 1/200 of a cell (two signed bytes, x then z), averaged over the four columns around it so
	 * neighbouring voxels move together. The new mesh starts from there and settles onto whole cells
	 * over the step, so the clouds never jump when one mesh replaces the other.
	 */
	private static byte[] settleCorners(Grid grid) {
		int n = grid.size;
		int side = n + 1;
		byte[] corners = new byte[side * side * 2];
		for (int v = 0; v < side; v++) {
			for (int u = 0; u < side; u++) {
				float x = 0.0F;
				float z = 0.0F;
				for (int b = v - 1; b <= v; b++) {
					for (int a = u - 1; a <= u; a++) {
						int i = Math.max(0, Math.min(n - 1, a)) + Math.max(0, Math.min(n - 1, b)) * n;
						x += grid.settle[2 * i];
						z += grid.settle[2 * i + 1];
					}
				}

				corners[2 * (u + v * side)] = (byte) Math.max(-127, Math.min(127, Math.round(x * 50.0F)));
				corners[2 * (u + v * side) + 1] = (byte) Math.max(-127, Math.min(127, Math.round(z * 50.0F)));
			}
		}

		return corners;
	}

	private static void emitColumn(Grid grid, FaceWriter out, FaceWriter fading, int dx, int dz, float[] light) {
		int i = grid.index(dx, dz);
		long m = grid.masks[i];
		long p = grid.previous == null ? m : grid.previous[i];
		if ((m | p) == 0L) {
			return;
		}

		int storm = stormLevel(grid.storms[i]);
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

		// Voxels that come or go grow out of the middle of their cell or shrink into it (see the vertex
		// shader), so each one is a closed box: faces towards everything but voxels of its own kind.
		if (appearing != 0L) {
			int flags = stormBits | APPEARING;
			emitFlagged(grid, fading, m, appearing & ~(appearing >>> 1), dx, dz, DIR_UP, flags, light, SHADE_NEW);
			emitFlagged(grid, fading, m, appearing & ~(appearing << 1), dx, dz, DIR_DOWN, flags, light, SHADE_NEW);
			for (int k = 0; k < 4; k++) {
				int n = neighbours[k];
				emitFlagged(grid, fading, m, appearing & ~(masks[n] & ~previous[n]), dx, dz, dirs[k], flags, light, SHADE_NEW);
			}
		}

		if (vanishing != 0L) {
			int flags = stormBits | VANISHING;
			emitFlagged(grid, fading, p, vanishing & ~(vanishing >>> 1), dx, dz, DIR_UP, flags, light, SHADE_OLD);
			emitFlagged(grid, fading, p, vanishing & ~(vanishing << 1), dx, dz, DIR_DOWN, flags, light, SHADE_OLD);
			for (int k = 0; k < 4; k++) {
				int n = neighbours[k];
				emitFlagged(grid, fading, p, vanishing & ~(previous[n] & ~masks[n]), dx, dz, dirs[k], flags, light, SHADE_OLD);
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

		CloudField field = new CloudField(mesh.shape(), mesh.aridity());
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
							out.put(x, y, z, 1, dir | stormLevel(storm[0]) << 3, 8, 6 | 6 << 4);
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
