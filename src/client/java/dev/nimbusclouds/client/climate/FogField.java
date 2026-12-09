package dev.nimbusclouds.client.climate;

import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the fog can lie around the camera, for the fog shader: one texel per voxel column (the clouds'
 * voxel width) over a square of {@link #CHUNKS} chunks, with
 * <ul>
 *   <li>the <b>floor</b>: the highest block of the column (ground, water, tree tops, roofs). Far from
 *   the camera, fog voxels only exist above it, so the fog never shows inside the terrain or a
 *   building; near the camera {@link FogOpenings} lets it creep into caves and doorways instead;</li>
 *   <li>the <b>pool</b> height: the ground smoothed over about a hundred blocks. Cold, damp air sinks:
 *   the fog lies from there up, so it fills valleys and lowlands, lies flat over water, and leaves
 *   peaks and high slopes (far above their smoothed surroundings) in the clear;</li>
 *   <li>how humid the land is ({@link AridityGrid#humidityAt}), faded out where the ground was never seen.</li>
 * </ul>
 * The render thread copies the remembered terrain now and then; the smoothing runs on a thread of its
 * own, and the result is an immutable {@link Snapshot} the renderer uploads as a texture.
 */
public final class FogField {
	public static final FogField INSTANCE = new FogField();
	private static final Logger LOGGER = LoggerFactory.getLogger("nimbusclouds");

	/** Chunks per side of the map: 2048 blocks. */
	public static final int CHUNKS = 128;
	private static final int BLOCKS = CHUNKS * 16;
	/** The map moves when the camera is this far from its centre, in blocks. */
	private static final int RECENTRE_BLOCKS = 192;
	/** How far the fog is drawn, in blocks: the map always covers it around the camera. */
	public static final int REACH = BLOCKS / 2 - RECENTRE_BLOCKS - 64;
	/** At most this often when only the terrain or the biomes changed. */
	private static final long REFRESH_NANOS = 2_000_000_000L;
	/** Smoothing of the ground, in chunks: a box blur of this radius, three times (about ±100 blocks in all). */
	private static final int BLUR = 2;
	/** Heights are stored as unsigned 16 bits, offset by this much. */
	public static final int HEIGHT_OFFSET = 2048;

	/**
	 * One map.
	 *
	 * @param originX    world X of the map's corner, in blocks (a multiple of 16 × cellWidth, so voxels line up with the world)
	 * @param cellWidth  width of a column, in blocks
	 * @param side       columns per side
	 * @param columns    side × side texels of four shorts, x fastest: floor + {@link #HEIGHT_OFFSET},
	 *                   (pool + {@link #HEIGHT_OFFSET}) × 8, humidity × 65535, 0
	 * @param lowest     lowest floor under any fog, world Y
	 * @param highest    highest pool height under any fog, world Y
	 * @param wettest    largest humidity in the map, 0..1 (0: no fog anywhere)
	 * @param serial     changes with every new map
	 */
	public record Snapshot(
		int originX, int originZ, int cellWidth, int side, short[] columns, float lowest, float highest, float wettest, int serial
	) {
		public String describe() {
			return String.format(Locale.ROOT, "fogmap=%d,%d/%d floor>=%.0f pool<=%.0f wet=%.2f", this.originX, this.originZ, this.cellWidth, this.lowest, this.highest, this.wettest);
		}
	}

	private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "Nimbus fog field");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		return thread;
	});
	private volatile @Nullable Snapshot snapshot;
	private @Nullable CompletableFuture<Snapshot> pending;
	private int originX = Integer.MIN_VALUE;
	private int originZ = Integer.MIN_VALUE;
	private int cellWidth;
	private int revision = -1;
	private @Nullable AridityGrid aridity;
	private long lastBuild;
	private int serial;
	private boolean failed;

	private FogField() {
	}

	/** The latest map, or null before the first one. */
	public @Nullable Snapshot snapshot() {
		return this.snapshot;
	}

	/** Forgets the map (another world, or the fog was switched off). Render thread. */
	public void reset() {
		this.snapshot = null;
		this.pending = null;
		this.originX = Integer.MIN_VALUE;
		this.revision = -1;
		this.aridity = null;
	}

	/** Starts a new map when the camera moved away, the voxel size changed or the land changed. Render thread. */
	public void update(Vec3 camera, int seaLevel, int cellWidth) {
		if (this.failed) {
			return;
		}

		if (this.pending != null) {
			if (!this.pending.isDone()) {
				return;
			}

			try {
				this.snapshot = this.pending.join();
			} catch (RuntimeException e) {
				LOGGER.error("Nimbus Clouds: fog map failed; no fog from here on", e);
				this.failed = true;
				this.snapshot = null;
			}

			this.pending = null;
		}

		boolean moved = this.originX == Integer.MIN_VALUE || cellWidth != this.cellWidth
			|| Math.abs(camera.x - (this.originX + BLOCKS / 2)) > RECENTRE_BLOCKS
			|| Math.abs(camera.z - (this.originZ + BLOCKS / 2)) > RECENTRE_BLOCKS;
		int revision = TerrainHeightCache.INSTANCE.revision();
		AridityGrid aridity = AridityMap.INSTANCE.grid();
		long now = System.nanoTime();
		boolean changed = revision != this.revision || aridity != this.aridity;
		if (!moved && (!changed || now - this.lastBuild < REFRESH_NANOS)) {
			return;
		}

		if (moved) {
			// Corners on multiples of both a chunk and a voxel column, so the voxels never shift when the map moves.
			int align = 16 * cellWidth;
			this.originX = (int) Math.floor((camera.x - BLOCKS / 2.0) / align) * align;
			this.originZ = (int) Math.floor((camera.z - BLOCKS / 2.0) / align) * align;
			this.cellWidth = cellWidth;
		}

		this.revision = revision;
		this.aridity = aridity;
		this.lastBuild = now;
		int chunkX = this.originX >> 4;
		int chunkZ = this.originZ >> 4;
		float[] means = new float[CHUNKS * CHUNKS];
		TerrainHeightCache.INSTANCE.copyChunkMeans(chunkX, chunkZ, CHUNKS, means);
		short[] cells = new short[CHUNKS * 4 * CHUNKS * 4];
		TerrainHeightCache.INSTANCE.copyHeights(chunkX, chunkZ, CHUNKS, cells);
		int originX = this.originX;
		int originZ = this.originZ;
		int serial = ++this.serial;
		this.pending = CompletableFuture.supplyAsync(
			() -> build(means, cells, aridity, originX, originZ, cellWidth, seaLevel, serial), this.worker
		);
	}

	private static Snapshot build(
		float[] means, short[] cells, AridityGrid aridity, int originX, int originZ, int cellWidth, int seaLevel, int serial
	) {
		// Per chunk: the smoothed ground and the humidity.
		int n = CHUNKS * CHUNKS;
		float[] value = new float[n];
		float[] weight = new float[n];
		for (int k = 0; k < n; k++) {
			if (!Float.isNaN(means[k])) {
				value[k] = means[k];
				weight[k] = 1.0F;
			}
		}

		float[] tmp = new float[n];
		for (int pass = 0; pass < 3; pass++) {
			blur(value, tmp, true);
			blur(tmp, value, false);
			blur(weight, tmp, true);
			blur(tmp, weight, false);
		}

		float[] pool = new float[n];
		float[] wet = new float[n];
		for (int j = 0; j < CHUNKS; j++) {
			for (int i = 0; i < CHUNKS; i++) {
				int k = i + j * CHUNKS;
				float w = weight[k];
				// Never below the water: seen through it, the sea floor must not fill with fog.
				pool[k] = Math.max(w > 1.0E-3F ? value[k] / w : seaLevel, seaLevel - 1.0F);
				// The fog stays over ground the client has seen, fading out at its edge.
				float known = smoothstep(0.35F, 0.85F, w);
				wet[k] = known <= 0.0F ? 0.0F : Math.min(1.0F, known * (float) aridity.humidityAt(originX + i * 16 + 8, originZ + j * 16 + 8));
			}
		}

		// Per voxel column: the floor (highest block), and the chunk values interpolated at its centre.
		int side = BLOCKS / cellWidth;
		int cellSide = CHUNKS * 4;
		short[] columns = new short[side * side * 4];
		float lowest = Float.MAX_VALUE;
		float highest = -Float.MAX_VALUE;
		float wettest = 0.0F;
		for (int j = 0; j < side; j++) {
			for (int i = 0; i < side; i++) {
				int x0 = i * cellWidth;
				int z0 = j * cellWidth;
				int floor = Short.MIN_VALUE;
				for (int cz = z0 >> 2; cz <= (z0 + cellWidth - 1) >> 2; cz++) {
					for (int cx = x0 >> 2; cx <= (x0 + cellWidth - 1) >> 2; cx++) {
						floor = Math.max(floor, cells[cx + cz * cellSide]);
					}
				}

				float centreX = (x0 + cellWidth * 0.5F) / 16.0F - 0.5F;
				float centreZ = (z0 + cellWidth * 0.5F) / 16.0F - 0.5F;
				float w = floor == Short.MIN_VALUE ? 0.0F : bilinear(wet, centreX, centreZ);
				float p = bilinear(pool, centreX, centreZ);
				int k = 4 * (i + j * side);
				columns[k] = (short) clamp16(floor == Short.MIN_VALUE ? 0 : floor + HEIGHT_OFFSET);
				columns[k + 1] = (short) clamp16(Math.round((p + HEIGHT_OFFSET) * 8.0F));
				columns[k + 2] = (short) clamp16(Math.round(w * 65535.0F));
				if (w * 65535.0F >= 256.0F) {
					lowest = Math.min(lowest, floor);
					highest = Math.max(highest, p);
					wettest = Math.max(wettest, w);
				}
			}
		}

		if (wettest <= 0.0F) {
			lowest = highest = seaLevel;
		}

		return new Snapshot(originX, originZ, cellWidth, side, columns, lowest, highest, wettest, serial);
	}

	private static int clamp16(int v) {
		return Math.max(0, Math.min(65535, v));
	}

	/** Bilinear sample of a per-chunk grid at fractional chunk coordinates (chunk centres at integers). */
	private static float bilinear(float[] grid, float x, float z) {
		x = Math.max(0.0F, Math.min(CHUNKS - 1.001F, x));
		z = Math.max(0.0F, Math.min(CHUNKS - 1.001F, z));
		int i = (int) x;
		int j = (int) z;
		float fx = x - i;
		float fz = z - j;
		int k = i + j * CHUNKS;
		float a = grid[k] + (grid[k + 1] - grid[k]) * fx;
		float b = grid[k + CHUNKS] + (grid[k + CHUNKS + 1] - grid[k + CHUNKS]) * fx;
		return a + (b - a) * fz;
	}

	/** Box blur of radius {@link #BLUR} along x (or z), with a running sum; the edges count as empty. */
	private static void blur(float[] in, float[] out, boolean alongX) {
		int stepInner = alongX ? 1 : CHUNKS;
		int stepOuter = alongX ? CHUNKS : 1;
		float scale = 1.0F / (2 * BLUR + 1);
		for (int o = 0; o < CHUNKS; o++) {
			int base = o * stepOuter;
			float sum = 0.0F;
			for (int k = 0; k <= BLUR && k < CHUNKS; k++) {
				sum += in[base + k * stepInner];
			}

			for (int k = 0; k < CHUNKS; k++) {
				out[base + k * stepInner] = sum * scale;
				int leave = k - BLUR;
				int enter = k + BLUR + 1;
				if (leave >= 0) {
					sum -= in[base + leave * stepInner];
				}

				if (enter < CHUNKS) {
					sum += in[base + enter * stepInner];
				}
			}
		}
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0F, Math.min(1.0F, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0F - 2.0F * t);
	}
}
