package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.jspecify.annotations.Nullable;

/**
 * The game's sky disc, with its rim lowered: seen from high up, the clouds slope down to a horizon
 * below eye level (see the sky cone in {@link NimbusCloudRenderer}), and the sky's own horizon, where
 * it fades into the fog colour, sinks with it instead of leaving a pale band above the clouds.
 */
public final class SkyHorizon {
	/** Same shape as vanilla's: a fan of a centre and 9 rim points, 16 blocks up, 512 out. */
	private static final int VERTICES = 10;
	private static final float HEIGHT = 16.0F;
	private static final float RADIUS = 512.0F;
	private static final int USAGE_VERTEX = GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_VERTEX;

	private static @Nullable MappableRingBuffer buffer;
	private static @Nullable GpuBufferSlice current;

	private SkyHorizon() {
	}

	/**
	 * Writes the disc with its rim lowered by {@code dip} blocks per block out, or clears it when the
	 * sky needs no change. Must run outside a render pass: the game extracts the sky's state before
	 * drawing, so it is done there.
	 */
	public static void prepare(float dip) {
		if (dip < 0.002F) {
			current = null;
			return;
		}

		if (buffer == null) {
			buffer = new MappableRingBuffer(() -> "Nimbus sky disc", USAGE_VERTEX, VERTICES * 12);
		}

		buffer.rotate();
		try (GpuBufferSlice.MappedView view = buffer.currentBuffer().map(false, true)) {
			ByteBuffer data = view.data().order(ByteOrder.nativeOrder());
			data.putFloat(0.0F).putFloat(HEIGHT).putFloat(0.0F);
			float rim = HEIGHT - RADIUS * dip;
			for (int i = -180; i <= 180; i += 45) {
				double a = Math.toRadians(i);
				data.putFloat((float) (RADIUS * Math.cos(a))).putFloat(rim).putFloat((float) (RADIUS * Math.sin(a)));
			}
		}

		current = buffer.currentBuffer().slice();
	}

	/** The lowered disc for this frame, or vanilla's when there is none. */
	public static GpuBufferSlice disc(GpuBufferSlice vanilla) {
		return current != null ? current : vanilla;
	}

	public static void close() {
		if (buffer != null) {
			buffer.close();
			buffer = null;
		}

		current = null;
	}
}
