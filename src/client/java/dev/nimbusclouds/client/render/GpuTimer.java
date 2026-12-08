package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.Locale;
import java.util.OptionalLong;
import org.jspecify.annotations.Nullable;

/**
 * Debugging aid: GPU time spent on each part of the cloud drawing, from timestamps written between
 * the draws. Results are read a few frames later, so the GPU never has to catch up with the CPU.
 */
final class GpuTimer {
	private static final int FRAMES = 4;
	private static final int MARKS = 24;
	/** Weight of each new frame in the running averages. */
	private static final double SMOOTHING = 0.05;

	private final String[] names;
	private final double[] averageNanos;
	private final int[][] labels = new int[FRAMES][MARKS];
	private final int[] counts = new int[FRAMES];
	private @Nullable GpuQueryPool pool;
	private int frame;

	GpuTimer(String... names) {
		this.names = names;
		this.averageNanos = new double[names.length];
	}

	/** Starts this frame's measurements: call before the first draw. */
	void begin(RenderPass renderPass) {
		if (this.pool == null) {
			this.pool = RenderSystem.getDevice().createTimestampQueryPool(FRAMES * MARKS);
		}

		this.frame = (this.frame + 1) % FRAMES;
		this.collect(this.frame);
		this.counts[this.frame] = 0;
		this.mark(renderPass, -1);
	}

	/** The time since the previous mark goes to {@code label} (an index into the names). */
	void mark(RenderPass renderPass, int label) {
		int k = this.counts[this.frame];
		if (this.pool == null || k >= MARKS) {
			return;
		}

		this.labels[this.frame][k] = label;
		this.counts[this.frame] = k + 1;
		renderPass.writeTimestamp(this.pool, this.frame * MARKS + k);
	}

	private void collect(int slot) {
		int n = this.counts[slot];
		if (this.pool == null || n < 2) {
			return;
		}

		OptionalLong[] values = this.pool.getValues(slot * MARKS, n);
		for (OptionalLong value : values) {
			if (value.isEmpty()) {
				return;
			}
		}

		double period = RenderSystem.getDevice().getDeviceInfo().timestampPeriod();
		double[] frameNanos = new double[this.names.length];
		for (int k = 1; k < n; k++) {
			int label = this.labels[slot][k];
			if (label >= 0 && label < frameNanos.length) {
				frameNanos[label] += (values[k].getAsLong() - values[k - 1].getAsLong()) * period;
			}
		}

		for (int i = 0; i < frameNanos.length; i++) {
			this.averageNanos[i] += (frameNanos[i] - this.averageNanos[i]) * SMOOTHING;
		}
	}

	String describe() {
		StringBuilder out = new StringBuilder();
		double total = 0.0;
		for (int i = 0; i < this.names.length; i++) {
			total += this.averageNanos[i];
			out.append(String.format(Locale.ROOT, " %s=%.2f", this.names[i], this.averageNanos[i] / 1.0e6));
		}

		return String.format(Locale.ROOT, "gpu=%.2fms", total / 1.0e6) + out;
	}

	void close() {
		if (this.pool != null) {
			this.pool.close();
			this.pool = null;
		}
	}
}
