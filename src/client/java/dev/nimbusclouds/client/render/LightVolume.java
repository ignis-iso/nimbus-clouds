package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * For the cloud shadows: the game's own sky and block light around the camera, block by block, as
 * the client's light engine has it. A cloud only takes away the light that comes from the sky, so
 * the shadow follows it: full in the open, fading under an overhang or into a room the way the
 * game's light fades there, none in caves, and less where torches or glowing blocks light things up.
 *
 * <p>A box of sections around the camera; each section is its sky light then its block light, 2048
 * bytes each, two values per byte exactly as the game stores them (a block's value is at index
 * y * 256 + z * 16 + x, low half first). Read on the render thread a few columns of sections per
 * frame, uploaded when something changed.
 */
final class LightVolume implements AutoCloseable {
	/** Width of the box in chunks and its height in sections: 160 × 96 blocks. */
	static final int CHUNKS = 10;
	static final int SECTIONS = 6;
	private static final int SECTION_BYTES = 4096;
	private static final int BYTES = CHUNKS * CHUNKS * SECTIONS * SECTION_BYTES;
	/** The box moves when the camera is this many chunks (or sections, up and down) from its centre. */
	private static final int RECENTRE_CHUNKS = 2;
	private static final int RECENTRE_SECTIONS = 1;
	/** Columns of sections read again per frame: the whole box every few frames. */
	private static final int COLUMNS_PER_FRAME = 6;
	/** At most this often, so changing light never re-uploads every frame. */
	private static final long UPLOAD_NANOS = 150_000_000L;
	private static final int USAGE_TEXEL = 2 | 256;

	private final byte[] data = new byte[BYTES];
	private final byte[] scratch = new byte[2048];
	private final byte[] inherit = new byte[2048];
	private @Nullable MappableRingBuffer gpu;
	private @Nullable ClientLevel level;
	private int originChunkX = Integer.MIN_VALUE;
	private int originChunkZ;
	private int originSectionY;
	private int nextColumn;
	private boolean dirty;
	private boolean complete;
	private long lastUploadNanos;

	/** Reads part of the box around the camera, the whole of it if the camera moved away. */
	void update(Vec3 camera) {
		Minecraft minecraft = Minecraft.getInstance();
		ClientLevel level = minecraft.level;
		if (level == null) {
			return;
		}

		int camChunkX = (int) Math.floor(camera.x / 16.0);
		int camChunkZ = (int) Math.floor(camera.z / 16.0);
		int camSectionY = (int) Math.floor(camera.y / 16.0);
		boolean moved = level != this.level
			|| this.originChunkX == Integer.MIN_VALUE
			|| Math.abs(camChunkX - (this.originChunkX + CHUNKS / 2)) > RECENTRE_CHUNKS
			|| Math.abs(camChunkZ - (this.originChunkZ + CHUNKS / 2)) > RECENTRE_CHUNKS
			|| Math.abs(camSectionY - (this.originSectionY + SECTIONS / 2)) > RECENTRE_SECTIONS;
		if (moved) {
			this.level = level;
			this.originChunkX = camChunkX - CHUNKS / 2;
			this.originChunkZ = camChunkZ - CHUNKS / 2;
			this.originSectionY = camSectionY - SECTIONS / 2;
			for (int column = 0; column < CHUNKS * CHUNKS; column++) {
				this.readColumn(level, column);
			}

			this.dirty = true;
			this.complete = true;
		} else {
			for (int n = 0; n < COLUMNS_PER_FRAME; n++) {
				this.readColumn(level, this.nextColumn);
				this.nextColumn = (this.nextColumn + 1) % (CHUNKS * CHUNKS);
			}
		}

		long now = System.nanoTime();
		if (this.dirty && (moved || now - this.lastUploadNanos >= UPLOAD_NANOS)) {
			this.upload();
			this.dirty = false;
			this.lastUploadNanos = now;
		}
	}

	/** One column of sections, top down: a sky section the game keeps no data for takes the light from above it. */
	private void readColumn(ClientLevel level, int column) {
		LayerLightEventListener sky = level.getLightEngine().getLayerListener(LightLayer.SKY);
		LayerLightEventListener block = level.getLightEngine().getLayerListener(LightLayer.BLOCK);
		int chunkX = this.originChunkX + column % CHUNKS;
		int chunkZ = this.originChunkZ + column / CHUNKS;
		boolean hasSky = level.dimensionType().hasSkyLight();
		boolean inheritReady = false;
		for (int s = SECTIONS - 1; s >= 0; s--) {
			int sectionY = this.originSectionY + s;
			int offset = (column + s * CHUNKS * CHUNKS) * SECTION_BYTES;
			SectionPos pos = SectionPos.of(chunkX, sectionY, chunkZ);

			// Sky light.
			DataLayer skyLayer = hasSky ? sky.getDataLayerData(pos) : null;
			if (!hasSky) {
				Arrays.fill(this.scratch, (byte) 0);
			} else if (skyLayer != null) {
				copyLayer(skyLayer, this.scratch);
				// Sections below without data of their own take this one's bottom row.
				fillFromRow(this.scratch, 0, this.inherit);
				inheritReady = true;
			} else {
				if (!inheritReady) {
					// The top of the box: ask the game what is right below this section's bottom (it looks further up).
					BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							p.set(chunkX * 16 + x, sectionY * 16, chunkZ * 16 + z);
							setNibble(this.inherit, z * 16 + x, sky.getLightValue(p));
						}
					}

					fillFromRow(this.inherit, 0, this.inherit);
					inheritReady = true;
				}

				System.arraycopy(this.inherit, 0, this.scratch, 0, 2048);
			}

			this.store(this.scratch, offset);

			// Block light: none where the game keeps no data.
			DataLayer blockLayer = block.getDataLayerData(pos);
			if (blockLayer == null) {
				Arrays.fill(this.scratch, (byte) 0);
			} else {
				copyLayer(blockLayer, this.scratch);
			}

			this.store(this.scratch, offset + 2048);
		}
	}

	private void store(byte[] layer, int offset) {
		if (!Arrays.equals(layer, 0, 2048, this.data, offset, offset + 2048)) {
			System.arraycopy(layer, 0, this.data, offset, 2048);
			this.dirty = true;
		}
	}

	private static void copyLayer(DataLayer layer, byte[] out) {
		if (layer.isDefinitelyHomogenous()) {
			int v = layer.get(0, 0, 0) & 15;
			Arrays.fill(out, (byte) (v | v << 4));
		} else {
			System.arraycopy(layer.getData(), 0, out, 0, 2048);
		}
	}

	/** Every row of {@code out} becomes row {@code y} of {@code layer} (each row is 256 values, 128 bytes). */
	private static void fillFromRow(byte[] layer, int y, byte[] out) {
		byte[] row = Arrays.copyOfRange(layer, y * 128, y * 128 + 128);
		for (int r = 0; r < 16; r++) {
			System.arraycopy(row, 0, out, r * 128, 128);
		}
	}

	private static void setNibble(byte[] layer, int index, int value) {
		int i = index >> 1;
		int shift = (index & 1) * 4;
		layer[i] = (byte) (layer[i] & ~(15 << shift) | (value & 15) << shift);
	}

	private void upload() {
		if (this.gpu == null) {
			this.gpu = new MappableRingBuffer(() -> "Nimbus light volume", USAGE_TEXEL, BYTES);
		}

		this.gpu.rotate();
		try (GpuBufferSlice.MappedView view = this.gpu.currentBuffer().map(false, true)) {
			ByteBuffer out = view.data();
			out.put(this.data, 0, BYTES);
		}
	}

	/** For the shader's LightBox vector: x, y, z of the box's corner relative to the camera, w 1 when there is a box (0 = none). */
	float[] uniform(Vec3 camera) {
		if (this.gpu == null || !this.complete) {
			return new float[4];
		}

		return new float[]{
			(float) (this.originChunkX * 16.0 - camera.x), (float) (this.originSectionY * 16.0 - camera.y), (float) (this.originChunkZ * 16.0 - camera.z), 1.0F
		};
	}

	@Nullable GpuBuffer buffer() {
		return this.gpu == null ? null : this.gpu.currentBuffer();
	}

	@Override
	public void close() {
		if (this.gpu != null) {
			this.gpu.close();
			this.gpu = null;
		}

		this.originChunkX = Integer.MIN_VALUE;
		this.level = null;
		this.complete = false;
	}
}
