package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * For the cloud shadows: block by block around the camera, the height above which each column is
 * open to the sky (see {@link TerrainHeightCache#skyTops}). A shadow only falls where the light it
 * takes away came from the sky: not in rooms, caves or under overhangs, however close to the surface,
 * and right up to the foot of a wall (the 4-block cells of the terrain heights could not tell the
 * ground next to a wall from the inside of a building, and left squares of light or shadow there).
 *
 * <p>One signed 16-bit height per block, x fastest, over a square of chunks around the camera wide
 * enough for the render distance. Refreshed on the render thread, chunk by chunk, when one changes.
 */
final class SkyHeights implements AutoCloseable {
	private static final int MIN_CHUNKS = 16;
	private static final int MAX_CHUNKS = 72;
	/** The square moves when the camera is this many chunks from its centre. */
	private static final int RECENTRE_CHUNKS = 4;
	/** At most this often, so building or breaking blocks never re-uploads every frame. */
	private static final long REFRESH_NANOS = 100_000_000L;
	private static final int USAGE_TEXEL = 2 | 256;

	private int chunks;
	private short[] heights = new short[0];
	/** The chunk arrays copied into each slot of the square: a slot is copied again only when its chunk's array changes. */
	private short[] @Nullable [] copied = new short[0][];
	private @Nullable MappableRingBuffer buffer;
	private @Nullable MappableRingBuffer empty;
	private int originChunkX = Integer.MIN_VALUE;
	private int originChunkZ = Integer.MIN_VALUE;
	private int revision = -1;
	private long lastRefreshNanos;

	/** Brings the heights up to date around the camera; {@code viewBlocks}: how far the game's terrain reaches. */
	void update(Vec3 camera, int viewBlocks) {
		int chunks = Math.max(MIN_CHUNKS, Math.min(MAX_CHUNKS, 2 * ((viewBlocks + 15) / 16) + 2 + 2 * RECENTRE_CHUNKS));
		chunks += chunks & 1;
		boolean resized = chunks != this.chunks;
		if (resized) {
			this.chunks = chunks;
			this.heights = new short[chunks * chunks * 256];
			this.copied = new short[chunks * chunks][];
			this.originChunkX = Integer.MIN_VALUE;
		}

		int camChunkX = (int) Math.floor(camera.x / 16.0);
		int camChunkZ = (int) Math.floor(camera.z / 16.0);
		boolean moved = this.originChunkX == Integer.MIN_VALUE
			|| Math.abs(camChunkX - (this.originChunkX + chunks / 2)) > RECENTRE_CHUNKS
			|| Math.abs(camChunkZ - (this.originChunkZ + chunks / 2)) > RECENTRE_CHUNKS;
		TerrainHeightCache cache = TerrainHeightCache.INSTANCE;
		int revision = cache.skyRevision();
		long now = System.nanoTime();
		if (!moved && (revision == this.revision || now - this.lastRefreshNanos < REFRESH_NANOS)) {
			return;
		}

		if (moved) {
			this.originChunkX = camChunkX - chunks / 2;
			this.originChunkZ = camChunkZ - chunks / 2;
			Arrays.fill(this.heights, Short.MIN_VALUE);
			Arrays.fill(this.copied, null);
		}

		this.revision = revision;
		this.lastRefreshNanos = now;
		int side = chunks * 16;
		boolean changed = moved;
		for (int cj = 0; cj < chunks; cj++) {
			for (int ci = 0; ci < chunks; ci++) {
				int slot = ci + cj * chunks;
				short[] tops = cache.skyTops(this.originChunkX + ci, this.originChunkZ + cj);
				if (tops == this.copied[slot]) {
					continue;
				}

				this.copied[slot] = tops;
				changed = true;
				int start = ci * 16 + cj * 16 * side;
				for (int z = 0; z < 16; z++) {
					if (tops == null) {
						Arrays.fill(this.heights, start + z * side, start + z * side + 16, Short.MIN_VALUE);
					} else {
						System.arraycopy(tops, z * 16, this.heights, start + z * side, 16);
					}
				}
			}
		}

		if (!changed) {
			return;
		}

		int bytes = this.heights.length * 2;
		if (this.buffer != null && this.buffer.size() < bytes) {
			this.buffer.close();
			this.buffer = null;
		}

		if (this.buffer == null) {
			this.buffer = new MappableRingBuffer(() -> "Nimbus sky heights", USAGE_TEXEL, bytes);
		}

		this.buffer.rotate();
		try (GpuBufferSlice.MappedView view = this.buffer.currentBuffer().map(false, true)) {
			ByteBuffer data = view.data();
			data.order(ByteOrder.nativeOrder()).asShortBuffer().put(this.heights);
		}
	}

	/** For the shader's SkyCut vector: x, z of the square's corner relative to the camera, camera y, blocks per side (0 = none). */
	float[] uniform(Vec3 camera) {
		if (this.buffer == null || this.originChunkX == Integer.MIN_VALUE) {
			return new float[4];
		}

		return new float[]{
			(float) (this.originChunkX * 16.0 - camera.x), (float) (this.originChunkZ * 16.0 - camera.z), (float) camera.y, this.chunks * 16
		};
	}

	GpuBuffer buffer() {
		if (this.buffer != null) {
			return this.buffer.currentBuffer();
		}

		if (this.empty == null) {
			this.empty = new MappableRingBuffer(() -> "Nimbus sky heights (none)", USAGE_TEXEL, 64);
		}

		return this.empty.currentBuffer();
	}

	@Override
	public void close() {
		if (this.buffer != null) {
			this.buffer.close();
			this.buffer = null;
		}

		if (this.empty != null) {
			this.empty.close();
			this.empty = null;
		}

		this.originChunkX = Integer.MIN_VALUE;
		this.revision = -1;
		Arrays.fill(this.copied, null);
	}
}
