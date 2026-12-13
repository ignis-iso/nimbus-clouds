package dev.nimbusclouds.client.cloud;

import dev.nimbusclouds.client.climate.Aridity;
import org.jspecify.annotations.Nullable;

/**
 * Curtains of rain hanging under the raining columns of a mesh, for rain seen from afar. Each is a
 * vertical quad from the cloud base down to the ground: the outline of every raining area, plus
 * slices through its inside every {@link #SLICE_BLOCKS} blocks, so the rain looks denser the more of
 * it the eye looks through.
 *
 * <p>The faces use the cloud face layout (8 bytes), followed by the mesh's flow grid, so they drift
 * with the wind exactly like the clouds above them:
 * 0-1: x (int16), 2-3: z (int16), 4: cloud base layer | outline angle (low 2 bits) << 6,
 * 5: direction | rain (1..3) << 3 | outline angle (high 2 bits) << 5,
 * 6, 7: the curtain at the quad's two ends (lower x or z first): how much rain it stands for (0..63)
 * << 2 | how much of it is snow (0..3). The rain is the mean of the four columns around that corner,
 * faded towards the edge of the raining area; the snow follows the cold land, smoothed over biome
 * edges. The shader blends both along the curtain, so the rain fades in at its edge, lightens or
 * thickens gradually where a shower meets a storm, and turns to snow gradually over cold land,
 * instead of in steps at every column.
 *
 * <p>The <b>outline angle</b> (16 steps) is the outward direction of the raining area's outline,
 * smoothed over a few columns: the voxel outline is a staircase of faces turned alternately north/south
 * and east/west, and the shader fades curtains seen edge-on and lays out its streaks along this smooth
 * direction instead, so the steps of the staircase do not show as stripes.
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
	 * @param land  the land under the clouds (where it is cold, it snows), or null to rain everywhere
	 */
	public static Faces build(CloudMesher.Mesh mesh, boolean giant, @Nullable Aridity land) {
		return build(mesh, giant, land, SLICE_BLOCKS);
	}

	/**
	 * @param sliceBlocks spacing of the slices: the distant rings space them out (each one then stands
	 *                    for more rain, so a raining area keeps its density), since every slice a pixel
	 *                    looks through costs as much as a near one
	 */
	public static Faces build(CloudMesher.Mesh mesh, boolean giant, @Nullable Aridity land, int sliceBlocks) {
		CloudShape shape = mesh.shape();
		int r = mesh.radius();
		int size = 2 * r + 3;
		int inner2 = mesh.innerRadius() * mesh.innerRadius();
		int r2 = r * r;
		double showerTop = shape.thickness() * CloudField.SHOWER_TOP_FACTOR;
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
					// Only the tower pours: a solid column from the base up. Not the anvil, nor the shelf cloud ahead.
					int lowest = Long.numberOfTrailingZeros(column);
					int solid = Long.numberOfTrailingZeros(~(column >>> lowest));
					amount = lowest <= 1 && solid * shape.cellHeight() > 160 ? 3 : 0;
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
		int slice = Math.max(1, Math.round((float) sliceBlocks / shape.cellWidth()));
		float[] seam = seamFade(r, mesh.innerRadius(), size);
		CloudMesher.FaceWriter out = new CloudMesher.FaceWriter(64 * 1024);
		for (int dz = -r; dz <= r; dz++) {
			for (int dx = -r; dx <= r; dx++) {
				int i = (dx + r + 1) + (dz + r + 1) * size;
				int amount = rain[i];
				if (amount <= 0) {
					continue;
				}

				int x = dx + r + 1;
				int z = dz + r + 1;
				int base = baseLayer[i];
				int outline = outlineAngle(edge, size, x, z);
				// Unknown neighbours count as the same rain: no curtain where the mesh just ends.
				int north = known(rain[i - size], amount);
				int south = known(rain[i + size], amount);
				int west = known(rain[i - 1], amount);
				int east = known(rain[i + 1], amount);
				// The outline, where the rain ends; and slices fixed in cloud space, so they do not jump when
				// the mesh is rebuilt elsewhere. Slices run on through lighter and heavier rain alike: their
				// strength changes along them, so they never stop on a line inside the rain.
				boolean sliceX = west > 0 && Math.floorMod(mesh.centerX() + dx, slice) == 0;
				boolean sliceZ = north > 0 && Math.floorMod(mesh.centerZ() + dz, slice) == 0;
				int cw = shape.cellWidth();
				if (north == 0 || sliceZ) {
					put(out, dx, dz, base, DIR_NORTH, amount, outline, end(mesh, land, rain, edge, seam, size, x, z, cw), end(mesh, land, rain, edge, seam, size, x + 1, z, cw));
				}

				if (south == 0) {
					put(out, dx, dz, base, DIR_SOUTH, amount, outline, end(mesh, land, rain, edge, seam, size, x, z + 1, cw), end(mesh, land, rain, edge, seam, size, x + 1, z + 1, cw));
				}

				if (west == 0 || sliceX) {
					put(out, dx, dz, base, DIR_WEST, amount, outline, end(mesh, land, rain, edge, seam, size, x, z, cw), end(mesh, land, rain, edge, seam, size, x, z + 1, cw));
				}

				if (east == 0) {
					put(out, dx, dz, base, DIR_EAST, amount, outline, end(mesh, land, rain, edge, seam, size, x + 1, z, cw), end(mesh, land, rain, edge, seam, size, x + 1, z + 1, cw));
				}
			}
		}

		int flowOffset = out.count * CloudMesher.BYTES_PER_FACE;
		int flowBytes = mesh.flow() == null ? 0 : mesh.flow().byteLength();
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

	/**
	 * How much rain a curtain stands for at the corner between columns u - 1, u and v - 1, v, 0..1:
	 * the mean rain of the four (unknown ones left out), thinning over the last 180 blocks to the edge.
	 */
	/** The byte for one end of a curtain, at corner (u, v): its {@link #strength} and how much of it is snow. */
	private static int end(
		CloudMesher.Mesh mesh, @Nullable Aridity land, byte[] rain, int[] edge, float[] seam, int size, int u, int v, int cellWidth
	) {
		int r = mesh.radius();
		int strength = Math.round(strength(rain, edge, seam, r, mesh.innerRadius(), size, u, v, cellWidth) * 63.0F);
		int snow = land == null ? 0 : (int) Math.round(3.0 * land.snowAt((mesh.centerX() + u - r - 1.0) * cellWidth, (mesh.centerZ() + v - r - 1.0) * cellWidth));
		return strength << 2 | snow;
	}

	private static float strength(byte[] rain, int[] edge, float[] seam, int radius, int innerRadius, int size, int u, int v, int cellWidth) {
		int sum = 0;
		int known = 0;
		for (int z = v - 1; z <= v; z++) {
			for (int x = u - 1; x <= u; x++) {
				int r = rain[Math.max(0, Math.min(size - 1, x)) + Math.max(0, Math.min(size - 1, z)) * size];
				if (r >= 0) {
					sum += r;
					known++;
				}
			}
		}

		if (known == 0) {
			return 0.0F;
		}

		float t = Math.min(1.0F, corner(edge, size, u, v) * 0.25F * cellWidth / 180.0F);
		float fade = t * t * (3.0F - 2.0F * t);
		return (sum / (3.0F * known) * fade * seamAt(seam, radius, innerRadius, size, Math.max(0, Math.min(size - 1, u)), Math.max(0, Math.min(size - 1, v))));
	}

	/**
	 * Per corner, how much of the rain this mesh draws near its rims, 0..1. The meshes meet edge to edge
	 * (a ring starts where the one inside it ends), and their rain areas, made of voxels of different
	 * widths, do not line up there: a curtain cut off at the rim would end in a hard vertical edge. So
	 * each mesh's rain fades out over the last tenth before its outer rim and the first tenth past its
	 * hole, and the curtains thin out softly at the seam instead.
	 */
	private static float[] seamFade(int r, int innerRadius, int size) {
		// Only the corners of raining columns are ever asked for: work each out on first use.
		float[] fade = new float[size * size];
		java.util.Arrays.fill(fade, Float.NaN);
		return fade;
	}

	/** The fade of {@link #seamFade} at corner (u, v), already clamped to the grid. */
	private static float seamAt(float[] fade, int r, int innerRadius, int size, int u, int v) {
		int i = u + v * size;
		float f = fade[i];
		if (f == f) {
			return f;
		}

		float outerWidth = Math.max(3.0F, r * 0.1F);
		float innerWidth = Math.max(3.0F, innerRadius * 0.1F);
		float d = (float) Math.hypot(u - r - 1, v - r - 1);
		f = smooth((r - d) / outerWidth);
		if (innerRadius > 0) {
			f *= smooth((d - innerRadius) / innerWidth);
		}

		fade[i] = f;
		return f;
	}

	private static float smooth(float t) {
		t = Math.max(0.0F, Math.min(1.0F, t));
		return t * t * (3.0F - 2.0F * t);
	}

	/**
	 * Distance to the edge of the rain at the corner between columns u - 1, u and v - 1, v: the mean of
	 * those four columns, in quarter columns (their sum), at most 255.
	 */
	private static int corner(int[] edge, int size, int u, int v) {
		int sum = 0;
		for (int z = v - 1; z <= v; z++) {
			for (int x = u - 1; x <= u; x++) {
				sum += Math.min(MAX_EDGE, edge[Math.max(0, Math.min(size - 1, x)) + Math.max(0, Math.min(size - 1, z)) * size]);
			}
		}

		return Math.min(255, sum);
	}

	private static void put(
		CloudMesher.FaceWriter out, int dx, int dz, int base, int direction, int amount, int outline, int endLow, int endHigh
	) {
		// A face with no outline around it (deep inside the rain) keeps its own direction.
		int angle = outline >= 0 ? outline : switch (direction) {
			case DIR_NORTH -> 12;
			case DIR_SOUTH -> 4;
			case DIR_WEST -> 8;
			default -> 0;
		};
		out.put(dx, base & 63, dz, angle & 3, direction | amount << 3 | (angle >> 2) << 5, endLow, endHigh);
	}

	/**
	 * Outward direction of the rain's outline near column (x, z), in 16 steps from +x (0) through +z (4),
	 * from the slope of the distance to the edge over two columns each way; -1 where that is flat.
	 */
	private static int outlineAngle(int[] edge, int size, int x, int z) {
		float gx = 0.0F;
		float gz = 0.0F;
		for (int k = -1; k <= 1; k++) {
			gx += sample(edge, size, x - 2, z + k) - sample(edge, size, x + 2, z + k);
			gz += sample(edge, size, x + k, z - 2) - sample(edge, size, x + k, z + 2);
		}

		if (gx * gx + gz * gz < 1.0F) {
			return -1;
		}

		double angle = Math.atan2(gz, gx);
		return (int) Math.floorMod(Math.round(angle / (Math.PI / 8.0)), 16L);
	}

	private static int sample(int[] edge, int size, int x, int z) {
		return Math.min(MAX_EDGE, edge[Math.max(0, Math.min(size - 1, x)) + Math.max(0, Math.min(size - 1, z)) * size]);
	}
}
