package dev.nimbusclouds.client.climate;

import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the fog can go near the camera, block by block: the air open to the sky, and from there a
 * limited way into whatever opens onto it (cave mouths, doorways, cracks, the space under trees and
 * overhangs), thinning as it goes. Walls, closed rooms and deep caves stay clear.
 *
 * <p>Over a box of about {@link #HALF_WIDTH} × 2 blocks around the camera and {@link #HEIGHT} blocks
 * high, a background thread reads the loaded chunks (block reads are lock-free snapshots, safe off
 * the render thread), marks the air each column has open above it, and spreads from there through
 * open blocks for up to {@link #DEPTH} steps. The result is one value per fog voxel, 0..255: the share
 * of the voxel the fog reaches, each block weighted by how far in it is (fading quickly past the
 * first few blocks). Further away the fog uses
 * the coarser rule of {@link FogField} (only above the highest block of each column).
 */
public final class FogOpenings {
	public static final FogOpenings INSTANCE = new FogOpenings();
	private static final Logger LOGGER = LoggerFactory.getLogger("nimbusclouds");

	/** How far the fog creeps into an opening, in blocks (steps through open blocks). */
	public static final int DEPTH = 16;
	private static final int HALF_WIDTH = 80;
	private static final int HEIGHT = 128;
	/** The box is rebuilt when the camera moved this far, in blocks... */
	private static final double MOVE_BLOCKS = 12.0;
	/** ...or the terrain changed, at most this often. */
	private static final long REFRESH_NANOS = 1_000_000_000L;

	private static final byte SOLID = 0;
	private static final byte OPEN = 1;
	/** Open and reached: depth 0 (open to the sky) is this, depth d is EXPOSED + d. */
	private static final byte EXPOSED = 2;

	/**
	 * One box of voxels.
	 *
	 * @param cellX  world X of the box's corner, in voxel columns (x × cellWidth is in blocks)
	 * @param layer  world Y of its bottom, in voxel layers (× cellHeight)
	 * @param side   voxels per horizontal side
	 * @param layers voxels high
	 * @param open   side × side × layers values, x fastest, then z, then y
	 */
	public record Snapshot(
		int cellX, int layer, int cellZ, int cellWidth, int cellHeight, int side, int layers, byte[] open, int serial
	) {
		public String describe() {
			return String.format(Locale.ROOT, "openings=%d,%d,%d %dx%d", this.cellX * this.cellWidth, this.layer * this.cellHeight, this.cellZ * this.cellWidth, this.side, this.layers);
		}
	}

	/** What the worker reads: the chunks over the box and the highest block of each 4×4 cell. */
	private record Job(
		LevelChunk[] chunks, int chunkX, int chunkZ, int chunkSide, short[] cells, int minSectionY, int originX, int originY, int originZ,
		int cellWidth, int cellHeight, int side, int layers, int serial
	) {
	}

	private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "Nimbus fog openings");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		return thread;
	});
	private volatile @Nullable Snapshot snapshot;
	private @Nullable CompletableFuture<@Nullable Snapshot> pending;
	private @Nullable Vec3 builtAt;
	private int builtCellWidth;
	private int builtCellHeight;
	private int revision = -1;
	private long lastBuild;
	private int serial;
	private long lastBuildMillis = -1L;

	private FogOpenings() {
	}

	public @Nullable Snapshot snapshot() {
		return this.snapshot;
	}

	/** Debugging aid: how long the last box took to build. */
	public long lastBuildMillis() {
		return this.lastBuildMillis;
	}

	public void reset() {
		this.snapshot = null;
		this.pending = null;
		this.builtAt = null;
		this.revision = -1;
	}

	/** Starts a new box when the camera moved or the terrain changed. Render thread; cheap (no block reads). */
	public void update(ClientLevel level, Vec3 camera, int cellWidth, int cellHeight) {
		if (this.pending != null) {
			if (!this.pending.isDone()) {
				return;
			}

			try {
				this.snapshot = this.pending.join();
			} catch (RuntimeException e) {
				// A chunk changed under the reader in a way it could not handle: try again next time.
				LOGGER.debug("Nimbus Clouds: fog openings build failed", e);
			}

			this.pending = null;
		}

		int revision = TerrainHeightCache.INSTANCE.revision();
		long now = System.nanoTime();
		boolean moved = this.builtAt == null || cellWidth != this.builtCellWidth || cellHeight != this.builtCellHeight
			|| this.builtAt.distanceToSqr(camera) > MOVE_BLOCKS * MOVE_BLOCKS;
		if (!moved && (revision == this.revision || now - this.lastBuild < REFRESH_NANOS)) {
			return;
		}

		this.builtAt = camera;
		this.builtCellWidth = cellWidth;
		this.builtCellHeight = cellHeight;
		this.revision = revision;
		this.lastBuild = now;

		// A multiple of 4 voxels, so the rows of the one-byte texture stay aligned.
		int side = ((2 * HALF_WIDTH + cellWidth - 1) / cellWidth + 3) & ~3;
		int layers = (HEIGHT + cellHeight - 1) / cellHeight;
		int cellX = (int) Math.floor((camera.x - HALF_WIDTH) / cellWidth);
		int cellZ = (int) Math.floor((camera.z - HALF_WIDTH) / cellWidth);
		// Centred on the ground under the camera (or the camera, when it is lower), a little more below than above.
		int ground = TerrainHeightCache.INSTANCE.highestAt(camera.x, camera.z);
		double middle = ground == Integer.MIN_VALUE ? camera.y : Math.min(camera.y, ground);
		int layer = (int) Math.floor((middle - HEIGHT * 0.6) / cellHeight);
		int originX = cellX * cellWidth;
		int originZ = cellZ * cellWidth;
		int originY = layer * cellHeight;
		int widthBlocks = side * cellWidth;
		int chunkX = originX >> 4;
		int chunkZ = originZ >> 4;
		int chunkSide = ((originX + widthBlocks - 1) >> 4) - chunkX + 1;
		chunkSide = Math.max(chunkSide, ((originZ + widthBlocks - 1) >> 4) - chunkZ + 1);
		LevelChunk[] chunks = new LevelChunk[chunkSide * chunkSide];
		for (int j = 0; j < chunkSide; j++) {
			for (int i = 0; i < chunkSide; i++) {
				chunks[i + j * chunkSide] = level.getChunkSource().getChunk(chunkX + i, chunkZ + j, ChunkStatus.FULL, false);
			}
		}

		short[] cells = new short[chunkSide * 4 * chunkSide * 4];
		TerrainHeightCache.INSTANCE.copyHeights(chunkX, chunkZ, chunkSide, cells);
		Job job = new Job(
			chunks, chunkX, chunkZ, chunkSide, cells, level.getMinSectionY(), originX, originY, originZ, cellWidth, cellHeight, side, layers,
			++this.serial
		);
		this.pending = CompletableFuture.supplyAsync(() -> {
			long start = System.nanoTime();
			Snapshot built = build(job);
			this.lastBuildMillis = (System.nanoTime() - start) / 1_000_000L;
			return built;
		}, this.worker);
	}

	/** Whether fog can be in this block: air, leaves, and what is replaced by placing a block (grass, snow), never water. */
	private static boolean open(BlockState state) {
		if (state.isAir()) {
			return true;
		}

		if (!state.getFluidState().isEmpty()) {
			return false;
		}

		return state.is(BlockTags.LEAVES) || state.canBeReplaced();
	}

	private static Snapshot build(Job job) {
		int w = job.side() * job.cellWidth();
		int h = job.layers() * job.cellHeight();
		int area = w * w;
		byte[] state = new byte[area * h];
		int cellSide = job.chunkSide() * 4;
		// Highest block of each column's 4×4 cell, relative to the box: above it everything is open sky.
		int[] top = new int[area];
		for (int z = 0; z < w; z++) {
			for (int x = 0; x < w; x++) {
				int bx = job.originX() + x - job.chunkX() * 16;
				int bz = job.originZ() + z - job.chunkZ() * 16;
				short cell = job.cells()[(bx >> 2) + (bz >> 2) * cellSide];
				top[x + z * w] = cell == Short.MIN_VALUE ? Integer.MIN_VALUE : cell - job.originY();
			}
		}

		// Blocks deeper than DEPTH below every surface around can never be reached: no need to read them.
		int[] reach = lowestNearby(top, w, DEPTH);
		int open = 0;
		for (int z = 0; z < w; z++) {
			for (int x = 0; x < w; x++) {
				int column = x + z * w;
				int t = top[column];
				if (t == Integer.MIN_VALUE) {
					continue;
				}

				int from = Math.min(h, Math.max(0, t));
				for (int y = from; y < h; y++) {
					state[column + y * area] = EXPOSED;
				}

				int bottom = Math.max(0, reach[column] - DEPTH);
				int bx = job.originX() + x - job.chunkX() * 16;
				int bz = job.originZ() + z - job.chunkZ() * 16;
				LevelChunk chunk = job.chunks()[(bx >> 4) + (bz >> 4) * job.chunkSide()];
				if (chunk == null) {
					continue;
				}

				LevelChunkSection[] sections = chunk.getSections();
				boolean sky = true;
				for (int y = from - 1; y >= bottom; y--) {
					int worldY = job.originY() + y;
					int index = (worldY >> 4) - job.minSectionY();
					boolean isOpen;
					if (index < 0 || index >= sections.length) {
						isOpen = false;
					} else {
						LevelChunkSection section = sections[index];
						isOpen = section.hasOnlyAir() || open(section.getBlockState(bx & 15, worldY & 15, bz & 15));
					}

					if (!isOpen) {
						sky = false;
					} else {
						state[column + y * area] = sky ? EXPOSED : OPEN;
						if (!sky) {
							open++;
						}
					}
				}
			}
		}

		// Spread from the open sky into the open blocks next to it, one step of depth per pass.
		if (open > 0) {
			int[] frontier = new int[Math.min(open, 1 << 20)];
			int count = 0;
			for (int k = 0; k < state.length && count < frontier.length; k++) {
				if (state[k] == OPEN && touches(state, k, EXPOSED, w, area)) {
					state[k] = EXPOSED + 1;
					frontier[count++] = k;
				}
			}

			int[] next = new int[frontier.length];
			for (int depth = 2; depth <= DEPTH && count > 0; depth++) {
				int nextCount = 0;
				for (int f = 0; f < count; f++) {
					int k = frontier[f];
					int x = k % w;
					int z = (k / w) % w;
					int y = k / area;
					nextCount = visit(state, x > 0 ? k - 1 : -1, depth, next, nextCount);
					nextCount = visit(state, x < w - 1 ? k + 1 : -1, depth, next, nextCount);
					nextCount = visit(state, z > 0 ? k - w : -1, depth, next, nextCount);
					nextCount = visit(state, z < w - 1 ? k + w : -1, depth, next, nextCount);
					nextCount = visit(state, y > 0 ? k - area : -1, depth, next, nextCount);
					nextCount = visit(state, y < h - 1 ? k + area : -1, depth, next, nextCount);
				}

				int[] swap = frontier;
				frontier = next;
				next = swap;
				count = nextCount;
			}
		}

		// Per voxel: the share the fog reaches, each block counting less the deeper in it is.
		int cw = job.cellWidth();
		int ch = job.cellHeight();
		int side = job.side();
		byte[] out = new byte[side * side * job.layers()];
		float perVoxel = 1.0F / (cw * cw * ch);
		for (int vy = 0; vy < job.layers(); vy++) {
			for (int vz = 0; vz < side; vz++) {
				for (int vx = 0; vx < side; vx++) {
					float sum = 0.0F;
					for (int y = vy * ch; y < (vy + 1) * ch; y++) {
						for (int z = vz * cw; z < (vz + 1) * cw; z++) {
							int row = z * w + y * area;
							for (int x = vx * cw; x < (vx + 1) * cw; x++) {
								int s = state[row + x];
								if (s >= EXPOSED) {
									float left = 1.0F - (s - EXPOSED) / (DEPTH + 1.0F);
									sum += left * left;
								}
							}
						}
					}

					out[vx + vz * side + vy * side * side] = (byte) Math.round(sum * perVoxel * 255.0F);
				}
			}
		}

		return new Snapshot(
			Math.floorDiv(job.originX(), cw), Math.floorDiv(job.originY(), ch), Math.floorDiv(job.originZ(), cw), cw, ch, side, job.layers(), out,
			job.serial()
		);
	}

	private static int visit(byte[] state, int k, int depth, int[] next, int count) {
		if (k >= 0 && state[k] == OPEN && count < next.length) {
			state[k] = (byte) (EXPOSED + depth);
			next[count++] = k;
		}

		return count;
	}

	private static boolean touches(byte[] state, int k, byte value, int w, int area) {
		int x = k % w;
		int z = (k / w) % w;
		return x > 0 && state[k - 1] == value || x < w - 1 && state[k + 1] == value || z > 0 && state[k - w] == value
			|| z < w - 1 && state[k + w] == value || k >= area && state[k - area] == value || k + area < state.length && state[k + area] == value;
	}

	/** For each column, the lowest top within this many blocks around it (unknown columns ignored). */
	private static int[] lowestNearby(int[] top, int w, int radius) {
		int[] rows = new int[top.length];
		int[] out = new int[top.length];
		for (int z = 0; z < w; z++) {
			for (int x = 0; x < w; x++) {
				int best = Integer.MAX_VALUE;
				for (int dx = Math.max(0, x - radius); dx <= Math.min(w - 1, x + radius); dx++) {
					int t = top[dx + z * w];
					if (t != Integer.MIN_VALUE) {
						best = Math.min(best, t);
					}
				}

				rows[x + z * w] = best;
			}
		}

		for (int z = 0; z < w; z++) {
			for (int x = 0; x < w; x++) {
				int best = Integer.MAX_VALUE;
				for (int dz = Math.max(0, z - radius); dz <= Math.min(w - 1, z + radius); dz++) {
					best = Math.min(best, rows[x + dz * w]);
				}

				out[x + z * w] = best == Integer.MAX_VALUE ? 0 : best;
			}
		}

		return out;
	}
}
