package dev.nimbusclouds.client.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * Highest blocks of every chunk the client has seen, so clouds can avoid mountains and buildings.
 * Each chunk keeps a 4×4 grid of maxima (one per 4×4 blocks).
 *
 * <p>Only touched on the client thread: reading a chunk's heightmap can write to the chunk, so
 * the mesher never reads chunks itself; it gets an immutable {@link TerrainGrid} snapshot.
 * Chunks are remembered after they unload (bounded LRU), so mountains you flew past keep
 * shaping the clouds. Chunks near the player are rescanned a few per tick, which picks up
 * new buildings without hooking block updates.
 */
public final class TerrainHeightCache {
	public static final TerrainHeightCache INSTANCE = new TerrainHeightCache();

	/** About 10 MB at most: a square of 5000 blocks. */
	private static final int MAX_CHUNKS = 100_000;
	private static final int RESCAN_PER_TICK = 24;
	private static final int RESCAN_RADIUS = 12;
	/** A chunk seen for the first time rises from this far below its real height. */
	private static final int NEW_CHUNK_DROP = 160;

	/** Chunks whose every column is remembered for the shadows (about 4 MB): the ones around the camera. */
	private static final int MAX_SKY_CHUNKS = 8192;

	private final Long2ObjectLinkedOpenHashMap<Entry> chunks = new Long2ObjectLinkedOpenHashMap<>();
	/**
	 * Per chunk, for each of its 256 columns (x fastest), the height above which it is open to the sky:
	 * the top of the highest block that stops movement or holds a fluid, leaves left out (the light
	 * comes through a canopy). Replaced, never changed in place, when the chunk changes.
	 */
	private final Long2ObjectLinkedOpenHashMap<short[]> skyTops = new Long2ObjectLinkedOpenHashMap<>();
	private int skyRevision;
	private @Nullable ClientLevel level;
	private int rescanIndex;
	/** Goes up whenever a stored chunk appears or changes. */
	private int revision;
	private long fadeMillis = 20_000L;

	/**
	 * @param cells  maximum height of each 4×4-block cell, x fastest
	 * @param max    maximum of the cells
	 * @param from   where the chunk's height eases from after it appeared or changed
	 * @param millis when it appeared or changed
	 */
	private record Entry(short[] cells, int max, float from, long millis) {
		float eased(long now, long fadeMillis) {
			float t = Math.min(1.0F, Math.max(0L, now - this.millis) / (float) fadeMillis);
			float weight = t * t * (3.0F - 2.0F * t);
			return this.from + (this.max - this.from) * weight;
		}
	}

	private TerrainHeightCache() {
	}

	public void onChunkLoad(ClientLevel level, LevelChunk chunk) {
		this.checkLevel(level);
		this.store(chunk);
	}

	public void onEndTick(Minecraft minecraft) {
		ClientLevel level = minecraft.level;
		if (level == null || minecraft.player == null) {
			return;
		}

		this.checkLevel(level);
		int side = 2 * RESCAN_RADIUS + 1;
		int centerX = minecraft.player.chunkPosition().x();
		int centerZ = minecraft.player.chunkPosition().z();
		for (int n = 0; n < RESCAN_PER_TICK; n++) {
			this.rescanIndex = (this.rescanIndex + 1) % (side * side);
			int x = centerX + this.rescanIndex % side - RESCAN_RADIUS;
			int z = centerZ + this.rescanIndex / side - RESCAN_RADIUS;
			LevelChunk chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
			if (chunk != null) {
				this.store(chunk);
			}
		}
	}

	private void checkLevel(ClientLevel level) {
		if (level != this.level) {
			this.level = level;
			this.chunks.clear();
			this.skyTops.clear();
			this.revision++;
			this.skyRevision++;
		}
	}

	private void store(LevelChunk chunk) {
		this.storeSkyTops(chunk);
		short[] cells = new short[16];
		Arrays.fill(cells, Short.MIN_VALUE);
		int max = Integer.MIN_VALUE;
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int h = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
				int cell = (x >> 2) + (z >> 2) * 4;
				cells[cell] = (short) Math.max(cells[cell], h);
				max = Math.max(max, h);
			}
		}

		long key = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
		long now = System.currentTimeMillis();
		// A chunk the ground map already knew eases from there; one nobody knew rises from below.
		float known = GroundMap.INSTANCE.grid().max(chunk.getPos().x() * 16, chunk.getPos().z() * 16, 16);
		float from = known > TerrainGrid.UNKNOWN ? known : max - NEW_CHUNK_DROP;
		Entry old = this.chunks.getAndMoveToLast(key);
		if (old != null) {
			if (Arrays.equals(old.cells(), cells)) {
				return;
			}

			// Ease from where the clouds currently think the ground is, so an edit never makes them pop.
			from = old.eased(now, this.fadeMillis);
		}

		this.chunks.putAndMoveToLast(key, new Entry(cells, max, from, now));
		this.revision++;
		while (this.chunks.size() > MAX_CHUNKS) {
			this.chunks.removeFirst();
		}
	}

	private void storeSkyTops(LevelChunk chunk) {
		short[] tops = new short[256];
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				tops[x + z * 16] = (short) chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
			}
		}

		long key = ChunkPos.pack(chunk.getPos().x(), chunk.getPos().z());
		short[] old = this.skyTops.getAndMoveToLast(key);
		if (old != null && Arrays.equals(old, tops)) {
			return;
		}

		this.skyTops.putAndMoveToLast(key, tops);
		this.skyRevision++;
		while (this.skyTops.size() > MAX_SKY_CHUNKS) {
			this.skyTops.removeFirst();
		}
	}

	/** Goes up whenever a chunk's {@link #skyTops} appear or change. */
	public int skyRevision() {
		return this.skyRevision;
	}

	/**
	 * A chunk's heights open to the sky, 256 columns x fastest, or null where not known. The array is
	 * never written after it is handed out: a changed chunk gets a new one.
	 */
	public short @Nullable [] skyTops(int chunkX, int chunkZ) {
		return this.skyTops.get(ChunkPos.pack(chunkX, chunkZ));
	}

	/**
	 * Copies the terrain around a world position into a snapshot the mesher can read on any thread.
	 *
	 * @param fadeInMillis how long a new or changed chunk takes to ease to its real height, so clouds never pop
	 */
	public TerrainGrid snapshot(double centerX, double centerZ, double radiusBlocks, long fadeInMillis) {
		this.fadeMillis = Math.max(1L, fadeInMillis);
		int r = (int) Math.ceil(radiusBlocks / 16.0) + 1;
		int chunkX = (int) Math.floor(centerX / 16.0) - r;
		int chunkZ = (int) Math.floor(centerZ / 16.0) - r;
		int chunkSide = 2 * r + 1;
		int side = chunkSide * TerrainGrid.CELLS_PER_CHUNK;
		float[] heights = new float[side * side];
		Arrays.fill(heights, TerrainGrid.UNKNOWN);
		long now = System.currentTimeMillis();
		boolean any = false;
		GroundMap.Grid ground = GroundMap.INSTANCE.grid();
		for (int cj = 0; cj < chunkSide; cj++) {
			for (int ci = 0; ci < chunkSide; ci++) {
				Entry entry = this.chunks.get(ChunkPos.pack(chunkX + ci, chunkZ + cj));
				if (entry == null) {
					// Never loaded: the ground map's height, where it has one.
					if (!ground.isEmpty()) {
						for (int c = 0; c < 16; c++) {
							float h = ground.at((chunkX + ci) * 16 + (c & 3) * 4 + 2, (chunkZ + cj) * 16 + (c >> 2) * 4 + 2);
							if (h > TerrainGrid.UNKNOWN) {
								heights[ci * 4 + (c & 3) + (cj * 4 + (c >> 2)) * side] = h;
								any = true;
							}
						}
					}

					continue;
				}

				// The whole chunk moves with its eased maximum.
				float shift = entry.eased(now, this.fadeMillis) - entry.max();
				short[] cells = entry.cells();
				for (int c = 0; c < 16; c++) {
					int i = ci * 4 + (c & 3);
					int j = cj * 4 + (c >> 2);
					heights[i + j * side] = cells[c] + shift;
				}

				any = true;
			}
		}

		return any ? new TerrainGrid(chunkX * 16, chunkZ * 16, side, heights) : TerrainGrid.EMPTY;
	}

	/** Changes whenever a remembered chunk appears or changes, so a copy of the heights knows it is stale. */
	public int revision() {
		return this.revision;
	}

	/**
	 * Writes the real highest block of every 4×4-block cell over a square of chunks, without easing:
	 * what the clouds must never cross. Cells never seen get {@link Short#MIN_VALUE}.
	 *
	 * @param out side × side cells, x fastest, where side = chunkSide × 4
	 */
	public void copyHeights(int chunkX, int chunkZ, int chunkSide, short[] out) {
		int side = chunkSide * TerrainGrid.CELLS_PER_CHUNK;
		Arrays.fill(out, 0, side * side, Short.MIN_VALUE);
		for (int cj = 0; cj < chunkSide; cj++) {
			for (int ci = 0; ci < chunkSide; ci++) {
				Entry entry = this.chunks.get(ChunkPos.pack(chunkX + ci, chunkZ + cj));
				if (entry == null) {
					continue;
				}

				short[] cells = entry.cells();
				for (int c = 0; c < 16; c++) {
					out[ci * 4 + (c & 3) + (cj * 4 + (c >> 2)) * side] = cells[c];
				}
			}
		}
	}

	/** The highest block of the 4×4 cell at a world position, or {@link Integer#MIN_VALUE} where never seen. */
	public int highestAt(double x, double z) {
		int bx = (int) Math.floor(x);
		int bz = (int) Math.floor(z);
		Entry entry = this.chunks.get(ChunkPos.pack(bx >> 4, bz >> 4));
		return entry == null ? Integer.MIN_VALUE : entry.cells()[((bx & 15) >> 2) + ((bz & 15) >> 2) * 4];
	}

	/**
	 * Writes the mean height of every chunk (its sixteen cells' highest blocks) over a square of chunks,
	 * NaN where never seen. One lookup per chunk, so it is cheap enough for the render thread: the fog
	 * copies it now and then and smooths it on its own thread.
	 *
	 * @param out chunkSide × chunkSide values, x fastest
	 */
	public void copyChunkMeans(int chunkX, int chunkZ, int chunkSide, float[] out) {
		for (int cj = 0; cj < chunkSide; cj++) {
			for (int ci = 0; ci < chunkSide; ci++) {
				Entry entry = this.chunks.get(ChunkPos.pack(chunkX + ci, chunkZ + cj));
				float mean = Float.NaN;
				if (entry != null) {
					int sum = 0;
					for (short h : entry.cells()) {
						sum += h;
					}

					mean = sum / 16.0F;
				}

				out[ci + cj * chunkSide] = mean;
			}
		}
	}
}
