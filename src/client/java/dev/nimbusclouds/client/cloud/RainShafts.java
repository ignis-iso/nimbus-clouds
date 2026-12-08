package dev.nimbusclouds.client.cloud;

/**
 * Curtains of rain hanging under the raining columns of a mesh, for rain seen from afar. Each is a
 * vertical quad from the cloud base down to the ground: the outline of every raining area, plus
 * slices through its inside every {@link #SLICE_BLOCKS} blocks, so the rain looks denser the more of
 * it the eye looks through.
 *
 * <p>The faces use the cloud face layout (8 bytes), followed by the mesh's flow grid, so they drift
 * with the wind exactly like the clouds above them:
 * 0-1: x (int16), 2-3: z (int16), 4: cloud base layer, 5: direction | rain (1..3) << 3,
 * 6: distance to the edge of the rain, in columns (0..{@link #MAX_EDGE}).
 */
public final class RainShafts {
	/** Spacing of the slices through a raining area, in blocks. */
	public static final int SLICE_BLOCKS = 48;

	/** Distance to the edge of the rain is counted up to this many columns. */
	public static final int MAX_EDGE = 120;
	/** Columns outside the mesh (or in its hole): the rain there is unknown, it neither ends nor starts. */
	private static final byte UNKNOWN = -1;

	private static final int DIR_NORTH = 2;
	private static final int DIR_SOUTH = 3;
	private static final int DIR_WEST = 4;
	private static final int DIR_EAST = 5;

	public record Faces(byte[] data, int count, int byteLength, int flowOffset, int sliceBlocks) {
		public static final Faces EMPTY = new Faces(new byte[CloudMesher.BYTES_PER_FACE], 0, 0, 0, SLICE_BLOCKS);
	}

	private RainShafts() {
	}

	/**
	 * @param giant whether the mesh holds giant cumulonimbus: their towers pour, their anvils do not
	 */
	public static Faces build(CloudMesher.Mesh mesh, boolean giant) {
		CloudShape shape = mesh.shape();
		int r = mesh.radius();
		int size = 2 * r + 3;
		int inner2 = mesh.innerRadius() * mesh.innerRadius();
		int r2 = r * r;
		double showerTop = shape.thickness() * 1.5;
		byte[] rain = new byte[size * size];
		java.util.Arrays.fill(rain, UNKNOWN);
		byte[] baseLayer = new byte[size * size];
		boolean any = false;
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				int d2 = dx * dx + dz * dz;
				if (d2 > r2 || d2 < inner2) {
					continue;
				}

				long column = mesh.column(dx, dz);
				rain[(dx + r + 1) + (dz + r + 1) * size] = 0;
				if (column == 0L) {
					continue;
				}

				int amount;
				if (giant) {
					amount = (column & 3L) != 0L ? 3 : 0;
				} else {
					int storm = mesh.storm(dx, dz);
					double top = (64 - Long.numberOfLeadingZeros(column)) * (double) shape.cellHeight();
					amount = storm > 0 ? storm : top > showerTop ? 1 : 0;
				}

				if (amount > 0) {
					int i = (dx + r + 1) + (dz + r + 1) * size;
					rain[i] = (byte) amount;
					baseLayer[i] = (byte) Long.numberOfTrailingZeros(column);
					any = true;
				}
			}
		}

		if (!any) {
			return Faces.EMPTY;
		}

		int[] edge = edgeDistance(rain, size);
		int slice = Math.max(1, Math.round((float) SLICE_BLOCKS / shape.cellWidth()));
		CloudMesher.FaceWriter out = new CloudMesher.FaceWriter(64 * 1024);
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				int i = (dx + r + 1) + (dz + r + 1) * size;
				int amount = rain[i];
				if (amount <= 0) {
					continue;
				}

				int base = baseLayer[i] | Math.min(MAX_EDGE, edge[i]) << 8;
				// Unknown neighbours count as the same rain: no curtain where the mesh just ends.
				int north = known(rain[i - size], amount);
				int south = known(rain[i + size], amount);
				int west = known(rain[i - 1], amount);
				int east = known(rain[i + 1], amount);
				// The outline, where the rain ends or lightens.
				if (north < amount) {
					put(out, dx, dz, base, DIR_NORTH, amount);
				}

				if (south < amount) {
					put(out, dx, dz, base, DIR_SOUTH, amount);
				}

				if (west < amount) {
					put(out, dx, dz, base, DIR_WEST, amount);
				}

				if (east < amount) {
					put(out, dx, dz, base, DIR_EAST, amount);
				}

				// Slices fixed in cloud space, so they do not jump when the mesh is rebuilt elsewhere.
				if (west >= amount && Math.floorMod(mesh.centerX() + dx, slice) == 0) {
					put(out, dx, dz, base, DIR_WEST, amount);
				}

				if (north >= amount && Math.floorMod(mesh.centerZ() + dz, slice) == 0) {
					put(out, dx, dz, base, DIR_NORTH, amount);
				}
			}
		}

		int flowOffset = out.count * CloudMesher.BYTES_PER_FACE;
		int flowBytes = mesh.flow() == null ? 0 : mesh.byteLength() - mesh.flowOffset();
		byte[] data = new byte[Math.max(CloudMesher.BYTES_PER_FACE, flowOffset + flowBytes)];
		System.arraycopy(out.data, 0, data, 0, flowOffset);
		if (flowBytes > 0) {
			System.arraycopy(mesh.faces(), mesh.flowOffset(), data, flowOffset, flowBytes);
		}

		return new Faces(data, out.count, flowOffset + flowBytes, flowOffset, slice * shape.cellWidth());
	}

	private static int known(byte neighbour, int amount) {
		return neighbour == UNKNOWN ? amount : neighbour;
	}

	/** Columns from each raining column to the nearest dry one (chamfer distance, diagonals ~1.4). */
	private static int[] edgeDistance(byte[] rain, int size) {
		int far = 4 * MAX_EDGE + 8;
		int[] d = new int[rain.length];
		for (int i = 0; i < rain.length; i++) {
			d[i] = rain[i] == 0 ? 0 : far;
		}

		// In thirds of a column: 3 straight, 4 diagonally.
		for (int z = 1; z < size - 1; z++) {
			for (int x = 1; x < size - 1; x++) {
				int i = x + z * size;
				d[i] = Math.min(d[i], Math.min(Math.min(d[i - 1] + 3, d[i - size] + 3), Math.min(d[i - size - 1] + 4, d[i - size + 1] + 4)));
			}
		}

		for (int z = size - 2; z >= 1; z--) {
			for (int x = size - 2; x >= 1; x--) {
				int i = x + z * size;
				d[i] = Math.min(d[i], Math.min(Math.min(d[i + 1] + 3, d[i + size] + 3), Math.min(d[i + size + 1] + 4, d[i + size - 1] + 4)));
			}
		}

		for (int i = 0; i < d.length; i++) {
			d[i] = d[i] / 3;
		}

		return d;
	}

	/** {@code base} carries the cloud base layer (low byte) and the edge distance (next byte). */
	private static void put(CloudMesher.FaceWriter out, int dx, int dz, int base, int direction, int amount) {
		out.put(dx, base & 63, dz, 0, direction | amount << 3, base >> 8, 0);
	}
}
