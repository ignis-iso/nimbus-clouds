package dev.nimbusclouds.client.terrain;

import dev.nimbusclouds.client.compat.FarViewCompat;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Height of the ground out to the farthest clouds, including where no chunk was ever loaded, so
 * clouds keep clear of mountains anywhere, not only around the player: the detailed clouds where
 * the chunks are not loaded yet, and the distant clouds over the land Distant Horizons, Voxy or
 * Sprez's Far View draws to the horizon.
 *
 * <p>Only in singleplayer: the heights come from the integrated server. Sprez's Far View, when
 * installed, answers with the same heights it draws, a whole block of columns at once; otherwise
 * the world generator is asked column by column, if it is quick enough (some mods' generators take
 * tens of milliseconds a column: then only the loaded chunks count, as before). Nearest land first,
 * on a low-priority thread, in cells of {@link #CELL} blocks holding the highest ground in them.
 */
public final class GroundMap {
	public static final GroundMap INSTANCE = new GroundMap();
	private static final Logger LOGGER = LoggerFactory.getLogger("nimbusclouds");

	/** Size of a cell, in blocks. */
	public static final int CELL = 32;
	/** Cells per side of a tile, the unit the map is filled and remembered in. */
	private static final int TILE = 16;
	private static final int TILE_BLOCKS = CELL * TILE;
	/** Ground this far past the farthest clouds is still looked up: they drift over it. */
	private static final int MARGIN_BLOCKS = 1024;
	/** A cell nothing is known about. */
	private static final short UNKNOWN = Short.MIN_VALUE;
	private static final long PUBLISH_NANOS = TimeUnit.MILLISECONDS.toNanos(1000);
	private static final long SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(40);
	/** The generator is given up on when a column takes longer than this on average. */
	private static final double SLOW_GENERATOR_MILLIS = 1.5;

	/** What the ground thread asks for heights; created on the client thread. */
	private record Source(int generation, ServerLevel level, FarViewCompat.@Nullable Heights farView) {
	}

	private volatile int generation;
	private volatile @Nullable Source source;
	private volatile int radiusBlocks;
	private volatile double centerX;
	private volatile double centerZ;
	private volatile Grid grid = Grid.EMPTY;
	private @Nullable ClientLevel level;
	private @Nullable Thread thread;

	// Owned by the ground thread.
	private final Long2ObjectOpenHashMap<short[]> tiles = new Long2ObjectOpenHashMap<>();
	private int ownGeneration = -1;
	private int scanCenterX = Integer.MIN_VALUE;
	private int scanCenterZ = Integer.MIN_VALUE;
	private int scanRing;
	private boolean dirty;
	private long lastPublish;
	private int publishedCenterX = Integer.MIN_VALUE;
	private int publishedCenterZ = Integer.MIN_VALUE;
	private int publishedRadius = -1;
	private boolean generatorSlow;
	private long generatorNanos;
	private int generatorColumns;

	private GroundMap() {
	}

	/**
	 * Immutable copy of the map around the camera, for mesh builds.
	 *
	 * @param heights highest ground of each cell, x fastest, {@link Short#MIN_VALUE} where unknown
	 */
	public record Grid(int originX, int originZ, int side, short[] heights) {
		public static final Grid EMPTY = new Grid(0, 0, 0, new short[0]);

		public boolean isEmpty() {
			return this.side == 0;
		}

		/** Highest ground in the cell holding this point, or {@link TerrainGrid#UNKNOWN}. */
		public float at(double worldX, double worldZ) {
			int i = (int) Math.floor((worldX - this.originX) / CELL);
			int j = (int) Math.floor((worldZ - this.originZ) / CELL);
			if (i < 0 || j < 0 || i >= this.side || j >= this.side) {
				return TerrainGrid.UNKNOWN;
			}

			short h = this.heights[i + j * this.side];
			return h == UNKNOWN ? TerrainGrid.UNKNOWN : h;
		}

		/** Highest ground over a square of blocks, or {@link TerrainGrid#UNKNOWN} when none of it is known. */
		public float max(double x0, double z0, double size) {
			int i0 = Math.max(0, (int) Math.floor((x0 - this.originX) / CELL));
			int j0 = Math.max(0, (int) Math.floor((z0 - this.originZ) / CELL));
			int i1 = Math.min(this.side - 1, (int) Math.floor((x0 + size - 1.0E-3 - this.originX) / CELL));
			int j1 = Math.min(this.side - 1, (int) Math.floor((z0 + size - 1.0E-3 - this.originZ) / CELL));
			float best = TerrainGrid.UNKNOWN;
			for (int j = j0; j <= j1; j++) {
				for (int i = i0; i <= i1; i++) {
					short h = this.heights[i + j * this.side];
					if (h != UNKNOWN) {
						best = Math.max(best, h);
					}
				}
			}

			return best;
		}

		/**
		 * The ground around a point as a terrain grid of {@code cellBlocks}-wide cells (each the highest
		 * ground under it), for the distant clouds; empty when nothing is known there.
		 */
		public TerrainGrid coarse(double centerX, double centerZ, double radiusBlocks, int cellBlocks) {
			if (this.isEmpty()) {
				return TerrainGrid.EMPTY;
			}

			int half = (int) Math.ceil(radiusBlocks / cellBlocks / 4.0) * 4;
			int side = 2 * half;
			int originX = (Math.floorDiv((int) Math.floor(centerX), cellBlocks) - half) * cellBlocks;
			int originZ = (Math.floorDiv((int) Math.floor(centerZ), cellBlocks) - half) * cellBlocks;
			float[] heights = new float[side * side];
			boolean any = false;
			for (int j = 0; j < side; j++) {
				for (int i = 0; i < side; i++) {
					float h = this.max(originX + i * cellBlocks, originZ + j * cellBlocks, cellBlocks);
					heights[i + j * side] = h;
					any |= h > TerrainGrid.UNKNOWN;
				}
			}

			return any ? TerrainGrid.coarse(originX, originZ, side, cellBlocks, heights) : TerrainGrid.EMPTY;
		}

		public String describe() {
			int known = 0;
			int max = UNKNOWN;
			for (short h : this.heights) {
				if (h != UNKNOWN) {
					known++;
					max = Math.max(max, h);
				}
			}

			return "ground=" + known + "/" + this.heights.length + (known > 0 ? " maxY=" + max : "");
		}
	}

	/** Tests only: behave as before the ground map (clouds know loaded chunks only, the sky sinks to the horizon). */
	public static volatile boolean disabledForTests = false;

	/** The latest copy, for new meshes. */
	public Grid grid() {
		return disabledForTests ? Grid.EMPTY : this.grid;
	}

	/** How far out clouds reach, in blocks; 0 when the ground does not matter. Call every frame. */
	public void request(int radiusBlocks) {
		this.radiusBlocks = radiusBlocks;
	}

	public void onEndTick(Minecraft minecraft) {
		ClientLevel level = minecraft.level;
		if (level == null) {
			if (this.level != null) {
				// Left the world: let go of it (and of the integrated server).
				this.level = null;
				this.generation++;
				this.source = null;
				this.grid = Grid.EMPTY;
			}

			return;
		}

		if (level != this.level) {
			this.level = level;
			int generation = ++this.generation;
			IntegratedServer server = minecraft.getSingleplayerServer();
			ServerLevel serverLevel = server == null ? null : server.getLevel(level.dimension());
			this.source = serverLevel == null ? null : new Source(generation, serverLevel, FarViewCompat.heights(serverLevel));
			this.grid = Grid.EMPTY;
		}

		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		this.centerX = camera.x;
		this.centerZ = camera.z;
		if (this.thread == null && this.source != null) {
			Thread t = new Thread(this::run, "Nimbus ground");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			t.start();
			this.thread = t;
		}
	}

	// ---- Everything below runs on the ground thread, which owns the tiles. ----

	private void run() {
		while (true) {
			try {
				if (!this.step()) {
					LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
				}
			} catch (Throwable t) {
				LOGGER.error("Nimbus Clouds: ground map failed; clouds only avoid the terrain of loaded chunks from here on", t);
				this.grid = Grid.EMPTY;
				return;
			}
		}
	}

	private static long key(int tileX, int tileZ) {
		return (long) tileX << 32 | tileZ & 0xFFFFFFFFL;
	}

	/** @return whether there was work, so the thread should not sleep */
	private boolean step() {
		int generation = this.generation;
		Source source = this.source;
		if (generation != this.ownGeneration) {
			this.ownGeneration = generation;
			this.tiles.clear();
			this.scanRing = 0;
			this.publishedRadius = -1;
			this.generatorSlow = false;
			this.generatorNanos = 0L;
			this.generatorColumns = 0;
			this.dirty = true;
			if (source != null && source.generation() == generation) {
				LOGGER.info("Nimbus Clouds: ground map from {}", source.farView() != null ? "Sprez's Far View" : "the world generator");
			}
		}

		if (source == null || source.generation() != generation || this.radiusBlocks <= 0) {
			return false;
		}

		boolean worked = false;
		int radius = this.radiusBlocks + MARGIN_BLOCKS;
		int rings = (radius + TILE_BLOCKS - 1) / TILE_BLOCKS;
		int centerX = Math.floorDiv((int) Math.floor(this.centerX), TILE_BLOCKS);
		int centerZ = Math.floorDiv((int) Math.floor(this.centerZ), TILE_BLOCKS);
		if (Math.max(Math.abs(centerX - this.scanCenterX), Math.abs(centerZ - this.scanCenterZ)) > 1) {
			this.scanCenterX = centerX;
			this.scanCenterZ = centerZ;
			this.scanRing = 0;
		}

		if (this.scanRing <= rings && !(source.farView() == null && this.generatorSlow)) {
			this.fill(source, rings);
			worked = true;
		}

		int cellX = Math.floorDiv((int) Math.floor(this.centerX), CELL);
		int cellZ = Math.floorDiv((int) Math.floor(this.centerZ), CELL);
		int cells = (radius + CELL - 1) / CELL;
		boolean moved = Math.max(Math.abs(cellX - this.publishedCenterX), Math.abs(cellZ - this.publishedCenterZ)) > 8;
		long now = System.nanoTime();
		if (cells != this.publishedRadius || moved || this.dirty && now - this.lastPublish > PUBLISH_NANOS) {
			this.publish(cellX, cellZ, cells);
			this.lastPublish = now;
			this.dirty = false;
			this.forgetFar(centerX, centerZ, rings + 2);
			worked = true;
		}

		return worked;
	}

	/** Looks up unknown tiles, nearest rings first, for a slice of time. */
	private void fill(Source source, int rings) {
		long start = System.nanoTime();
		while (this.scanRing <= rings && System.nanoTime() - start < SLICE_NANOS) {
			int d = this.scanRing;
			for (int j = -d; j <= d; j++) {
				boolean edge = j == -d || j == d;
				for (int i = -d; i <= d; i += edge || d == 0 ? 1 : 2 * d) {
					int tx = this.scanCenterX + i;
					int tz = this.scanCenterZ + j;
					long key = key(tx, tz);
					if (!this.tiles.containsKey(key)) {
						short[] tile = source.farView() != null ? farViewTile(source.farView(), tx, tz) : this.generatorTile(source.level(), tx, tz);
						if (tile == null) {
							return;
						}

						this.tiles.put(key, tile);
						this.dirty = true;
					}
				}
			}

			this.scanRing++;
		}
	}

	/** A tile from Far View: columns 16 blocks apart, two by two in each cell (as Far View asks, with a one-column rim). */
	private static short[] farViewTile(FarViewCompat.Heights heights, int tx, int tz) {
		int step = CELL / 2;
		int n = TILE * 2 + 2;
		int[] block = heights.block(tx * TILE_BLOCKS - step, tz * TILE_BLOCKS - step, n, step);
		short[] tile = new short[TILE * TILE];
		Arrays.fill(tile, UNKNOWN);
		for (int j = 1; j <= TILE * 2; j++) {
			for (int i = 1; i <= TILE * 2; i++) {
				int c = (i - 1) / 2 + (j - 1) / 2 * TILE;
				tile[c] = (short) Math.max(tile[c], clamp(block[i + j * n]));
			}
		}

		return tile;
	}

	/** A tile from the world generator, one column per cell; null once the generator proves too slow. */
	private short @Nullable [] generatorTile(ServerLevel level, int tx, int tz) {
		var generator = level.getChunkSource().getGenerator();
		var random = level.getChunkSource().randomState();
		short[] tile = new short[TILE * TILE];
		long start = System.nanoTime();
		for (int c = 0; c < tile.length; c++) {
			int x = tx * TILE_BLOCKS + (c % TILE) * CELL + CELL / 2;
			int z = tz * TILE_BLOCKS + (c / TILE) * CELL + CELL / 2;
			tile[c] = clamp(generator.getFirstFreeHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level, random));
		}

		this.generatorNanos += System.nanoTime() - start;
		this.generatorColumns += tile.length;
		double millis = this.generatorNanos / 1.0E6 / this.generatorColumns;
		if (this.generatorColumns >= tile.length * 4 && millis > SLOW_GENERATOR_MILLIS) {
			this.generatorSlow = true;
			LOGGER.info("Nimbus Clouds: the world generator takes {} ms a column; distant clouds only avoid loaded terrain", String.format("%.1f", millis));
			return null;
		}

		return tile;
	}

	private static short clamp(int y) {
		return (short) Math.max(-4000, Math.min(Short.MAX_VALUE, y));
	}

	private void publish(int cellX, int cellZ, int cells) {
		int side = 2 * cells + 1;
		int originCellX = cellX - cells;
		int originCellZ = cellZ - cells;
		short[] heights = new short[side * side];
		Arrays.fill(heights, UNKNOWN);
		int tx0 = Math.floorDiv(originCellX, TILE);
		int tz0 = Math.floorDiv(originCellZ, TILE);
		int tx1 = Math.floorDiv(originCellX + side - 1, TILE);
		int tz1 = Math.floorDiv(originCellZ + side - 1, TILE);
		for (int tz = tz0; tz <= tz1; tz++) {
			for (int tx = tx0; tx <= tx1; tx++) {
				short[] tile = this.tiles.get(key(tx, tz));
				if (tile == null) {
					continue;
				}

				for (int c = 0; c < tile.length; c++) {
					int i = tx * TILE + c % TILE - originCellX;
					int j = tz * TILE + c / TILE - originCellZ;
					if (i >= 0 && j >= 0 && i < side && j < side) {
						heights[i + j * side] = tile[c];
					}
				}
			}
		}

		this.grid = new Grid(originCellX * CELL, originCellZ * CELL, side, heights);
		this.publishedCenterX = cellX;
		this.publishedCenterZ = cellZ;
		this.publishedRadius = cells;
	}

	private void forgetFar(int centerX, int centerZ, int keep) {
		this.tiles.keySet().removeIf((long key) -> {
			int tx = (int) (key >> 32);
			int tz = (int) key;
			return Math.max(Math.abs(tx - centerX), Math.abs(tz - centerZ)) > keep;
		});
	}
}
