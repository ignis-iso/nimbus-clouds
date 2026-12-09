package dev.nimbusclouds.client.climate;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where the land is dry (biomes where rain never falls: deserts, savannas, badlands), so the clouds can
 * thin out over it. Two sources, one value per {@link #CELL}-block cell:
 * <ul>
 *   <li>the biomes of every chunk the client has loaded (works on any server; remembered after they unload);</li>
 *   <li>in single-player, the world generator itself, asked about cells nobody has loaded yet, so the
 *   distant clouds already know where the deserts are.</li>
 * </ul>
 * A background thread owns the cells and publishes a smoothed {@link AridityGrid} around the camera
 * now and then; the mesher threads only read that snapshot.
 *
 * <p>Each cell also keeps a second value, how humid the land is (see {@link #wet}): the volumetric
 * fog gathers over swamps, rivers and the sea, and never over a desert. And a third, how cold it is
 * (see {@link #cold}): rain seen from afar falls as snow there.
 */
public final class AridityMap {
	public static final AridityMap INSTANCE = new AridityMap();
	private static final Logger LOGGER = LoggerFactory.getLogger("nimbusclouds");

	/** Size of a cell, in blocks. */
	public static final int CELL = 64;
	private static final int CHUNKS_PER_CELL = CELL / 16;
	/** Land this far past the farthest clouds is still looked up: the clouds drift over it. */
	private static final int MARGIN_BLOCKS = 1024;
	/** Smoothing, in cells: a box blur of this radius, twice. */
	private static final int BLUR = 2;
	/** Remembered cells; beyond this the ones far from the camera are forgotten. */
	private static final int MAX_CELLS = 400_000;
	/** Generator samples are taken this high up, where the biome answered is the surface one, not a cave. */
	private static final int SAMPLE_Y = 256;
	/** A chunk's dryness is stored as 0..SEEN_MAX in four bits; 15 means never seen. */
	private static final int SEEN_MAX = 14;
	private static final long PUBLISH_NANOS = TimeUnit.MILLISECONDS.toNanos(1000);
	private static final long PREDICT_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(40);

	private record ChunkSample(int generation, int chunkX, int chunkZ, int value, int wet, int cold) {
	}

	@FunctionalInterface
	private interface BiomeLookup {
		Holder<Biome> at(int quartX, int quartY, int quartZ);
	}

	/** What the generator thread needs to predict biomes; created on the client thread. */
	private record Generator(int generation, ServerLevel level) {
	}

	private final ConcurrentLinkedQueue<ChunkSample> samples = new ConcurrentLinkedQueue<>();
	private volatile int generation;
	private volatile @Nullable Generator generator;
	private volatile double centerX;
	private volatile double centerZ;
	private volatile int radiusBlocks;
	/** Same as radiusBlocks, for the fog (it needs the humidity even when dry land does not shape the clouds). */
	private volatile int fogRadiusBlocks;
	private volatile AridityGrid grid = AridityGrid.EMPTY;
	private @Nullable ClientLevel level;
	private @Nullable Thread thread;

	private AridityMap() {
	}

	/** How dry each biome is: 1 where rain never falls, 0 elsewhere. */
	private static int dry(Holder<Biome> biome) {
		return biome.value().hasPrecipitation() ? 0 : 1;
	}

	/**
	 * How humid each biome is, 0..1, for the fog. Biomes where rain never falls are 0, so a desert never
	 * gets fog; swamps and mangroves are the foggiest, then rivers, jungles, dense forests and the sea;
	 * plains and other open land get a little.
	 */
	/** 1 where precipitation falls as snow at ground level (snowy plains, snowy taiga, frozen peaks...), 0 elsewhere. */
	static int cold(Holder<Biome> biome) {
		return biome.value().hasPrecipitation() && biome.value().getBaseTemperature() < 0.15F ? 1 : 0;
	}

	static float wet(Holder<Biome> biome) {
		if (!biome.value().hasPrecipitation()) {
			return 0.0F;
		}

		if (biome.is(Biomes.SWAMP) || biome.is(Biomes.MANGROVE_SWAMP)) {
			return 1.0F;
		}

		if (biome.is(BiomeTags.IS_RIVER)) {
			return 0.9F;
		}

		if (biome.is(BiomeTags.IS_JUNGLE)) {
			return 0.8F;
		}

		if (biome.is(Biomes.DARK_FOREST) || biome.is(Biomes.PALE_GARDEN)) {
			return 0.75F;
		}

		if (biome.is(BiomeTags.IS_OCEAN)) {
			return 0.7F;
		}

		if (biome.is(BiomeTags.IS_FOREST) || biome.is(BiomeTags.IS_TAIGA)) {
			return 0.55F;
		}

		if (biome.is(BiomeTags.IS_BEACH)) {
			return 0.5F;
		}

		// Plains, meadows, snowy land, mountains: a thin morning haze at most (the relief keeps peaks above it).
		return 0.3F;
	}

	/** The biome of a loaded chunk at a block (the API differs between Minecraft versions). */
	private static Holder<Biome> chunkBiome(LevelChunk chunk, int x, int y, int z) {
		return chunk.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
	}

	/** The snapshot to shape new meshes with. */
	public AridityGrid grid() {
		return this.grid;
	}

	/** How far out the clouds reach, in blocks; 0 when dry land should not matter. Call every frame. */
	public void request(int radiusBlocks) {
		this.radiusBlocks = radiusBlocks;
	}

	/** How far out the fog needs the humidity, in blocks; 0 when the fog is off. Call every frame. */
	public void requestFog(int radiusBlocks) {
		this.fogRadiusBlocks = radiusBlocks;
	}

	public void onChunkLoad(ClientLevel level, LevelChunk chunk) {
		this.checkLevel(Minecraft.getInstance(), level);
		int minX = chunk.getPos().getMinBlockX();
		int minZ = chunk.getPos().getMinBlockZ();
		int dry = 0;
		float wet = 0.0F;
		int cold = 0;
		for (int q = 0; q < 16; q++) {
			int x = (q & 3) * 4 + 2;
			int z = (q >> 2) * 4 + 2;
			int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
			Holder<Biome> biome = chunkBiome(chunk, minX + x, y, minZ + z);
			dry += dry(biome);
			wet += wet(biome);
			cold += cold(biome);
		}

		this.samples.add(new ChunkSample(
			this.generation, chunk.getPos().x(), chunk.getPos().z(), Math.round(dry * SEEN_MAX / 16.0F), Math.round(wet * SEEN_MAX / 16.0F),
			Math.round(cold * SEEN_MAX / 16.0F)
		));
	}

	public void onEndTick(Minecraft minecraft) {
		ClientLevel level = minecraft.level;
		if (level == null) {
			if (this.level != null) {
				// Left the world: let go of it (and of the integrated server's generator).
				this.level = null;
				this.generation++;
				this.generator = null;
				this.grid = AridityGrid.EMPTY;
			}

			return;
		}

		this.checkLevel(minecraft, level);
		Vec3 camera = minecraft.gameRenderer.mainCamera().position();
		this.centerX = camera.x;
		this.centerZ = camera.z;
		if (this.thread == null) {
			Thread t = new Thread(this::run, "Nimbus aridity");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			t.start();
			this.thread = t;
		}
	}

	private void checkLevel(Minecraft minecraft, ClientLevel level) {
		if (level == this.level) {
			return;
		}

		this.level = level;
		int generation = ++this.generation;
		IntegratedServer server = minecraft.getSingleplayerServer();
		ServerLevel serverLevel = server == null ? null : server.getLevel(level.dimension());
		this.generator = serverLevel == null ? null : new Generator(generation, serverLevel);
		this.grid = AridityGrid.EMPTY;
	}

	// ---- Everything below runs on the aridity thread, which owns the cells. ----

	/** Per cell: the dryness of each of its 4×4 chunks, four bits each (15 = not seen). */
	private final Long2LongOpenHashMap seen = new Long2LongOpenHashMap();
	/** Per cell: dryness predicted by the generator, 0..100. */
	private final Long2ByteOpenHashMap predicted = new Long2ByteOpenHashMap();
	/** Per cell: the humidity of each chunk, laid out as in {@link #seen}. */
	private final Long2LongOpenHashMap seenWet = new Long2LongOpenHashMap();
	/** Per cell: humidity predicted by the generator, 0..100. */
	private final Long2ByteOpenHashMap predictedWet = new Long2ByteOpenHashMap();
	/** Per cell: how cold each chunk is, laid out as in {@link #seen}. */
	private final Long2LongOpenHashMap seenCold = new Long2LongOpenHashMap();
	/** Per cell: coldness predicted by the generator, 0..100. */
	private final Long2ByteOpenHashMap predictedCold = new Long2ByteOpenHashMap();
	private int ownGeneration = -1;
	private @Nullable BiomeLookup lookup;
	private int scanCenterX;
	private int scanCenterZ;
	private int scanRing;
	private boolean dirty;
	private long lastPublish;
	private int publishedCenterX;
	private int publishedCenterZ;
	private int publishedRadius = -1;

	private static long key(int cellX, int cellZ) {
		return (long) cellX & 0xFFFFFFFFL | (long) cellZ << 32;
	}

	private void run() {
		this.seen.defaultReturnValue(-1L);
		this.predicted.defaultReturnValue((byte) -1);
		this.seenWet.defaultReturnValue(-1L);
		this.predictedWet.defaultReturnValue((byte) -1);
		this.seenCold.defaultReturnValue(-1L);
		this.predictedCold.defaultReturnValue((byte) -1);
		while (true) {
			try {
				if (!this.step()) {
					LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
				}
			} catch (Throwable t) {
				LOGGER.error("Nimbus Clouds: dry-land map failed; clouds ignore biomes from here on", t);
				this.grid = AridityGrid.EMPTY;
				return;
			}
		}
	}

	/** @return whether there was work, so the thread should not sleep */
	private boolean step() {
		int generation = this.generation;
		if (generation != this.ownGeneration) {
			this.ownGeneration = generation;
			this.seen.clear();
			this.predicted.clear();
			this.seenWet.clear();
			this.predictedWet.clear();
			this.seenCold.clear();
			this.predictedCold.clear();
			this.lookup = null;
			this.scanRing = 0;
			this.publishedRadius = -1;
			this.dirty = true;
			Generator g = this.generator;
			if (g != null && g.generation() == generation) {
				var resolver = g.level().getChunkSource().getGenerator().getBiomeSource().createUncachedResolver(g.level().getChunkSource().randomState());
				this.lookup = resolver::getNoiseBiome;
			}
		}

		boolean worked = false;
		ChunkSample sample;
		while ((sample = this.samples.poll()) != null) {
			if (sample.generation() == generation) {
				int cx = Math.floorDiv(sample.chunkX(), CHUNKS_PER_CELL);
				int cz = Math.floorDiv(sample.chunkZ(), CHUNKS_PER_CELL);
				int shift = (Math.floorMod(sample.chunkX(), CHUNKS_PER_CELL) + Math.floorMod(sample.chunkZ(), CHUNKS_PER_CELL) * CHUNKS_PER_CELL) * 4;
				long key = key(cx, cz);
				long old = this.seen.get(key);
				long now = old & ~(15L << shift) | (long) sample.value() << shift;
				if (now != old) {
					this.seen.put(key, now);
					this.dirty = true;
				}

				long oldWet = this.seenWet.get(key);
				long nowWet = oldWet & ~(15L << shift) | (long) sample.wet() << shift;
				if (nowWet != oldWet) {
					this.seenWet.put(key, nowWet);
					this.dirty = true;
				}

				long oldCold = this.seenCold.get(key);
				long nowCold = oldCold & ~(15L << shift) | (long) sample.cold() << shift;
				if (nowCold != oldCold) {
					this.seenCold.put(key, nowCold);
					this.dirty = true;
				}
			}

			worked = true;
		}

		int radius = Math.max(this.radiusBlocks, this.fogRadiusBlocks);
		if (radius <= 0) {
			return worked;
		}

		int cells = (radius + MARGIN_BLOCKS + CELL - 1) / CELL;
		int centerX = (int) Math.floor(this.centerX / CELL);
		int centerZ = (int) Math.floor(this.centerZ / CELL);
		if (this.lookup != null) {
			if (Math.max(Math.abs(centerX - this.scanCenterX), Math.abs(centerZ - this.scanCenterZ)) > 2) {
				this.scanCenterX = centerX;
				this.scanCenterZ = centerZ;
				this.scanRing = 0;
			}

			if (this.scanRing <= cells) {
				this.predict(cells);
				worked = true;
			}
		}

		boolean moved = Math.max(Math.abs(centerX - this.publishedCenterX), Math.abs(centerZ - this.publishedCenterZ)) > 4;
		long now = System.nanoTime();
		if (cells != this.publishedRadius || moved || this.dirty && now - this.lastPublish > PUBLISH_NANOS) {
			this.publish(centerX, centerZ, cells);
			this.lastPublish = now;
			this.dirty = false;
			this.forgetFar(centerX, centerZ, cells);
			worked = true;
		}

		return worked;
	}

	/** Asks the generator about unknown cells, nearest rings first, for a slice of time. */
	private void predict(int cells) {
		long start = System.nanoTime();
		int quartY = QuartPos.fromBlock(SAMPLE_Y);
		while (this.scanRing <= cells && System.nanoTime() - start < PREDICT_SLICE_NANOS) {
			int d = this.scanRing;
			for (int j = -d; j <= d; j++) {
				boolean edge = j == -d || j == d;
				for (int i = -d; i <= d; i += edge || d == 0 ? 1 : 2 * d) {
					int cx = this.scanCenterX + i;
					int cz = this.scanCenterZ + j;
					long key = key(cx, cz);
					if (!this.predicted.containsKey(key)) {
						int x = cx * CELL + CELL / 2;
						int z = cz * CELL + CELL / 2;
						Holder<Biome> biome = this.lookup.at(QuartPos.fromBlock(x), quartY, QuartPos.fromBlock(z));
						this.predicted.put(key, (byte) (dry(biome) * 100));
						this.predictedWet.put(key, (byte) Math.round(wet(biome) * 100.0F));
						this.predictedCold.put(key, (byte) (cold(biome) * 100));
						this.dirty = true;
					}
				}
			}

			this.scanRing++;
		}
	}

	/** How dry a cell is, 0..1, or NaN when nothing is known about it. */
	private float cellValue(long key) {
		return cellValue(this.seen, this.predicted, key);
	}

	/** How dry (or humid, with the humidity maps) a cell is, 0..1, or NaN when nothing is known about it. */
	private static float cellValue(Long2LongOpenHashMap seenMap, Long2ByteOpenHashMap predictedMap, long key) {
		long s = seenMap.get(key);
		if (s != -1L) {
			int sum = 0;
			int known = 0;
			for (int k = 0; k < 64; k += 4) {
				int v = (int) (s >>> k & 15L);
				if (v != 15) {
					sum += v;
					known++;
				}
			}

			if (known > 0) {
				return sum / (float) (known * SEEN_MAX);
			}
		}

		byte p = predictedMap.get(key);
		return p < 0 ? Float.NaN : p / 100.0F;
	}

	private void publish(int centerX, int centerZ, int cells) {
		int side = 2 * cells + 1;
		int originX = centerX - cells;
		int originZ = centerZ - cells;
		float[] value = new float[side * side];
		float[] wet = new float[side * side];
		float[] cold = new float[side * side];
		float[] weight = new float[side * side];
		boolean any = false;
		for (int j = 0; j < side; j++) {
			for (int i = 0; i < side; i++) {
				long key = key(originX + i, originZ + j);
				float v = this.cellValue(key);
				if (!Float.isNaN(v)) {
					float w = cellValue(this.seenWet, this.predictedWet, key);
					value[i + j * side] = v;
					wet[i + j * side] = Float.isNaN(w) ? 0.0F : w;
					float c = cellValue(this.seenCold, this.predictedCold, key);
					cold[i + j * side] = Float.isNaN(c) ? 0.0F : c;
					weight[i + j * side] = 1.0F;
					any = true;
				}
			}
		}

		if (!any) {
			this.grid = AridityGrid.EMPTY;
		} else {
			float[] tmp = new float[side * side];
			for (int pass = 0; pass < 2; pass++) {
				blur(value, tmp, side, true);
				blur(tmp, value, side, false);
				blur(wet, tmp, side, true);
				blur(tmp, wet, side, false);
				blur(cold, tmp, side, true);
				blur(tmp, cold, side, false);
				blur(weight, tmp, side, true);
				blur(tmp, weight, side, false);
			}

			for (int k = 0; k < value.length; k++) {
				value[k] = weight[k] > 1.0E-4F ? Math.min(1.0F, value[k] / weight[k]) : 0.0F;
				wet[k] = weight[k] > 1.0E-4F ? Math.min(1.0F, wet[k] / weight[k]) : 0.0F;
				cold[k] = weight[k] > 1.0E-4F ? Math.min(1.0F, cold[k] / weight[k]) : 0.0F;
			}

			this.grid = new AridityGrid(originX, originZ, side, value, wet, cold);
		}

		this.publishedCenterX = centerX;
		this.publishedCenterZ = centerZ;
		this.publishedRadius = cells;
	}

	/** Box blur of radius {@link #BLUR} along x (or z), with a running sum. */
	private static void blur(float[] in, float[] out, int side, boolean alongX) {
		int stepInner = alongX ? 1 : side;
		int stepOuter = alongX ? side : 1;
		float scale = 1.0F / (2 * BLUR + 1);
		for (int o = 0; o < side; o++) {
			int base = o * stepOuter;
			float sum = 0.0F;
			for (int k = -BLUR; k <= BLUR; k++) {
				if (k >= 0 && k < side) {
					sum += in[base + k * stepInner];
				}
			}

			for (int k = 0; k < side; k++) {
				out[base + k * stepInner] = sum * scale;
				int leave = k - BLUR;
				int enter = k + BLUR + 1;
				if (leave >= 0) {
					sum -= in[base + leave * stepInner];
				}

				if (enter < side) {
					sum += in[base + enter * stepInner];
				}
			}
		}
	}

	/** Keeps memory bounded: once there are too many cells, the ones far outside the view are dropped. */
	private void forgetFar(int centerX, int centerZ, int cells) {
		int keep = cells + cells / 2 + 16;
		if (this.seen.size() > MAX_CELLS) {
			this.seen.keySet().removeIf((long key) -> far(key, centerX, centerZ, keep));
		}

		if (this.predicted.size() > MAX_CELLS) {
			this.predicted.keySet().removeIf((long key) -> far(key, centerX, centerZ, keep));
			this.scanRing = 0;
		}

		// The humidity maps hold the same cells as the dryness ones.
		if (this.seenWet.size() > this.seen.size()) {
			this.seenWet.keySet().removeIf((long key) -> !this.seen.containsKey(key));
		}

		if (this.predictedWet.size() > this.predicted.size()) {
			this.predictedWet.keySet().removeIf((long key) -> !this.predicted.containsKey(key));
		}

		if (this.seenCold.size() > this.seen.size()) {
			this.seenCold.keySet().removeIf((long key) -> !this.seen.containsKey(key));
		}

		if (this.predictedCold.size() > this.predicted.size()) {
			this.predictedCold.keySet().removeIf((long key) -> !this.predicted.containsKey(key));
		}
	}

	private static boolean far(long key, int centerX, int centerZ, int keep) {
		int x = (int) key;
		int z = (int) (key >> 32);
		return Math.max(Math.abs(x - centerX), Math.abs(z - centerZ)) > keep;
	}
}
