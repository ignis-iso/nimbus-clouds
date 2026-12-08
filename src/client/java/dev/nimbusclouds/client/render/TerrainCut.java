package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * The real height of the ground and of everything built on it around the camera, for the shaders:
 * no cloud or rain is drawn below it. The meshes keep clear of the terrain too, but they are built
 * every few seconds and then drift with the wind; this cut is exact at every frame, so a cloud
 * never passes through a mountain or a building and never shows inside one.
 *
 * <p>One signed 16-bit height per 4×4-block cell, x fastest, over a square of chunks centred near
 * the camera. Refreshed on the render thread when the remembered terrain changes or the camera
 * moves away from the square's centre.
 */
final class TerrainCut implements AutoCloseable {
	/** Width of the square, in chunks: 1536 blocks, more than the farthest render distance. */
	private static final int CHUNKS = 96;
	static final int SIDE = CHUNKS * 4;
	private static final int BYTES = SIDE * SIDE * 2;
	/** The square moves when the camera is this many chunks from its centre. */
	private static final int RECENTRE_CHUNKS = 8;
	/** At most this often, so building or breaking blocks never re-uploads every frame. */
	private static final long REFRESH_NANOS = 200_000_000L;
	private static final int USAGE_TEXEL = 2 | 256;

	private final short[] heights = new short[SIDE * SIDE];
	private @Nullable MappableRingBuffer buffer;
	/** Smallest texel buffer, bound when the cut is off: every cloud pipeline expects one. */
	private @Nullable MappableRingBuffer empty;
	private int originChunkX = Integer.MIN_VALUE;
	private int originChunkZ = Integer.MIN_VALUE;
	private int revision = -1;
	private long lastRefreshNanos;
	private boolean active;

	/** Brings the heights up to date for this frame; with {@code enabled} false the shaders cut nothing. */
	void update(boolean enabled, Vec3 camera) {
		this.active = enabled;
		if (!enabled) {
			return;
		}

		int camChunkX = (int) Math.floor(camera.x / 16.0);
		int camChunkZ = (int) Math.floor(camera.z / 16.0);
		boolean moved = this.originChunkX == Integer.MIN_VALUE
			|| Math.abs(camChunkX - (this.originChunkX + CHUNKS / 2)) > RECENTRE_CHUNKS
			|| Math.abs(camChunkZ - (this.originChunkZ + CHUNKS / 2)) > RECENTRE_CHUNKS;
		int revision = TerrainHeightCache.INSTANCE.revision();
		long now = System.nanoTime();
		if (!moved && (revision == this.revision || now - this.lastRefreshNanos < REFRESH_NANOS)) {
			return;
		}

		if (moved) {
			this.originChunkX = camChunkX - CHUNKS / 2;
			this.originChunkZ = camChunkZ - CHUNKS / 2;
		}

		this.revision = revision;
		this.lastRefreshNanos = now;
		TerrainHeightCache.INSTANCE.copyHeights(this.originChunkX, this.originChunkZ, CHUNKS, this.heights);
		if (this.buffer == null) {
			this.buffer = new MappableRingBuffer(() -> "Nimbus terrain heights", USAGE_TEXEL, BYTES);
		}

		this.buffer.rotate();
		try (GpuBufferSlice.MappedView view = this.buffer.currentBuffer().map(false, true)) {
			ByteBuffer data = view.data();
			ShortBuffer shorts = data.order(ByteOrder.nativeOrder()).asShortBuffer();
			shorts.put(this.heights);
		}
	}

	/** For the shaders' TerrainCut vector: x, z of the square's corner relative to the camera, camera y, cells per side (0 = off). */
	float[] uniform(Vec3 camera) {
		if (!this.active || this.buffer == null) {
			return new float[]{0.0F, 0.0F, 0.0F, 0.0F};
		}

		return new float[]{
			(float) (this.originChunkX * 16.0 - camera.x), (float) (this.originChunkZ * 16.0 - camera.z), (float) camera.y, SIDE
		};
	}

	GpuBuffer buffer() {
		if (this.active && this.buffer != null) {
			return this.buffer.currentBuffer();
		}

		if (this.empty == null) {
			this.empty = new MappableRingBuffer(() -> "Nimbus terrain heights (none)", USAGE_TEXEL, 64);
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
	}
}
