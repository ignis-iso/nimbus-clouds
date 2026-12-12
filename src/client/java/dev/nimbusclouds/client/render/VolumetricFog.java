package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.climate.AridityMap;
import dev.nimbusclouds.client.climate.FogField;
import dev.nimbusclouds.client.climate.FogOpenings;
import dev.nimbusclouds.client.compat.IrisCompat;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.weather.LocalWeather;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Volumetric ground fog, made of voxels the size of the clouds' ones: one full-screen pass after the
 * world (terrain, water, clouds, rain) and before the hand. For each pixel the shader walks the ray
 * voxel by voxel, from the camera to the scene depth, adding up how much fog each voxel holds, and
 * blends the result over the frame: the fog stops at whatever is closer and hides what is behind it.
 * Each voxel is lit by the face the ray entered through (tops brightest), so its edges show, like the
 * clouds'. Further out the voxels double in width every few steps, as the distant clouds do.
 *
 * <p>How much fog a voxel holds is the product of
 * <ul>
 *   <li>the <b>relief</b>: a shallow layer, a few dozen blocks thick, over the smoothed ground of
 *   {@link FogField}, thinning (and fraying, voxel by voxel) towards its top. Valleys, lowlands and
 *   water lie in it; peaks rise above it;</li>
 *   <li>where fog <b>can be</b>: never inside terrain or buildings. Near the camera
 *   {@link FogOpenings} lets it creep a little way into caves, doorways and cracks; further out it
 *   lies only above the highest block of each column;</li>
 *   <li>the <b>weather</b> ({@link #weather}), at any hour: radiation fog after clear, calm nights
 *   (thickest at dawn, burnt off by the sun through the morning, unless clouds hide it), mist while it
 *   rains and for a few game hours after, haze that lingers under a grey sky, and now and then a
 *   foggy day, when the fog stays all day. Strong wind thins it;</li>
 *   <li>the <b>humidity</b> of the biomes ({@link AridityMap}): swamps the most, deserts none.</li>
 * </ul>
 * Slow noise drifting with the wind breaks the layer into banks. The light is the game's fog colour
 * (so it matches the horizon) plus sunlight scattered forwards. The fog never covers more than
 * {@link #MAX_ALPHA} of what is behind it, always less than the clouds do.
 *
 * <p>All the per-frame work on the CPU is a few uniforms; the maps are built on their own threads.
 */
public final class VolumetricFog implements AutoCloseable {
	public static final VolumetricFog INSTANCE = new VolumetricFog();

	private static final Logger LOGGER = LogUtils.getLogger();
	private static final int UBO_SIZE = 12 * 16;
	private static final int USAGE_UBO = 2 | 128;
	private static final int USAGE_TEXTURE = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
	/** Extinction per block in the thickest fog (swamp at dawn): one voxel of 4 blocks lets through about 85%. */
	private static final float DENSITY = 0.04F;
	/** Most of what is behind that the fog may hide, at most (times the cloud opacity): clouds are always more opaque. */
	private static final float MAX_ALPHA = 0.8F;
	/** Thickness of the fog layer over its pool height, in blocks, at its thickest. */
	private static final float THICKNESS = 30.0F;
	/** How fast the fog banks drift, as a share of the wind speed. */
	private static final double DRIFT = 0.35;
	/** The noise texture: texels per side, each {@link #NOISE_TEXEL} blocks wide; it repeats every 2048 blocks. */
	private static final int NOISE_SIDE = 256;
	private static final int NOISE_TEXEL = 8;
	/** Radiation fog through the day, every two hours from midnight (the last is midnight again). */
	private static final float[] DAY_CURVE = {0.62F, 0.78F, 0.92F, 1.0F, 0.6F, 0.2F, 0.06F, 0.04F, 0.05F, 0.15F, 0.3F, 0.46F, 0.62F};
	/** Changes in how much fog there is (weather, leaving the water) ease in over about this long. */
	private static final float EASE_SECONDS = 1.5F;

	private final GpuTimer gpuTimer = new GpuTimer("fog", "upsample");
	private static final org.joml.Vector4fc CLEAR = new Vector4f(0.0F);
	/** The fog at half the screen's resolution, before it is brought up and blended (see fog_upsample). */
	private @Nullable GpuTexture half;
	private @Nullable GpuTextureView halfView;
	private @Nullable MappableRingBuffer ubo;
	private final MapTexture columns = new MapTexture("Nimbus fog columns", GpuFormat.RGBA16_UINT, 8);
	private final MapTexture openings = new MapTexture("Nimbus fog openings", GpuFormat.R8_UNORM, 1);
	private final MapTexture noise = new MapTexture("Nimbus fog noise", GpuFormat.R8_UNORM, 1);
	private float amount = -1.0F;
	private long lastNanos = System.nanoTime();
	private boolean failed;
	private boolean drawnThisFrame;
	private String lastInfo = "never";

	/** A texture rebuilt from a map whenever the map's serial changes. */
	private static final class MapTexture {
		final String label;
		final GpuFormat format;
		final int bytesPerTexel;
		@Nullable GpuTexture texture;
		@Nullable GpuTextureView view;
		@Nullable ByteBuffer buffer;
		int width;
		int height;
		int serial = -1;

		MapTexture(String label, GpuFormat format, int bytesPerTexel) {
			this.label = label;
			this.format = format;
			this.bytesPerTexel = bytesPerTexel;
		}

		/** Uploads new contents (written into the buffer by {@code fill}) when the serial changed. */
		void upload(int width, int height, int serial, java.util.function.Consumer<ByteBuffer> fill) {
			if (this.texture == null || this.width != width || this.height != height) {
				this.close();
				this.texture = RenderSystem.getDevice().createTexture(() -> this.label, USAGE_TEXTURE, this.format, width, height, 1, 1);
				this.view = RenderSystem.getDevice().createTextureView(this.texture);
				this.width = width;
				this.height = height;
			} else if (serial == this.serial) {
				return;
			}

			int bytes = width * height * this.bytesPerTexel;
			if (this.buffer == null || this.buffer.capacity() < bytes) {
				this.buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
			}

			this.buffer.clear();
			fill.accept(this.buffer);
			this.buffer.flip();
			RenderSystem.getDevice().createCommandEncoder().writeToTexture(this.texture, this.buffer, 0, 0, 0, 0, width, height);
			this.serial = serial;
		}

		void close() {
			if (this.view != null) {
				this.view.close();
				this.view = null;
			}

			if (this.texture != null) {
				this.texture.close();
				this.texture = null;
			}

			this.serial = -1;
		}
	}

	private VolumetricFog() {
	}

	/**
	 * Whether the fog is on: setting on, Nimbus on, no failure, and with a shader pack only when Nimbus
	 * draws its clouds over the pack.
	 */
	public static boolean enabled() {
		NimbusConfig config = NimbusConfig.get();
		return config.enabled && config.volumetricFog && !INSTANCE.failed && (!IrisCompat.shaderPackInUse() || NimbusCloudRenderer.enabled());
	}

	/** Called after the world's translucent pass, before outlines and the hand. Never throws. */
	public void render() {
		// Iris drops what is drawn there with a pack on: then the fog goes over its finished frame.
		if (!IrisCompat.shaderPackInUse()) {
			this.renderNow();
		}
	}

	/**
	 * Over a shader pack's finished frame, after the clouds (see NimbusCloudRenderer), with the camera
	 * rotation pushed back on the model-view stack. Never throws.
	 */
	public void renderOverShaderPack() {
		this.renderNow();
	}

	private void renderNow() {
		this.drawnThisFrame = false;
		try {
			this.doRender();
		} catch (RuntimeException e) {
			LOGGER.error("Nimbus Clouds: volumetric fog failed; switching it off for this session", e);
			this.failed = true;
			this.release();
		}
	}

	private void doRender() {
		Minecraft minecraft = Minecraft.getInstance();
		ClientLevel level = minecraft.level;
		if (!enabled() || level == null || !level.dimensionType().hasSkyLight()) {
			if (this.columns.texture != null || FogField.INSTANCE.snapshot() != null) {
				this.release();
			}

			return;
		}

		NimbusConfig config = NimbusConfig.get();
		LevelRenderState state = minecraft.gameRenderer.gameRenderState().levelRenderState;
		CameraRenderState camera = state.cameraRenderState;
		Vec3 pos = camera.pos;
		int reach = Math.min(minecraft.options.renderDistance().get() * 16, FogField.REACH);
		AridityMap.INSTANCE.requestFog(reach + 256);
		FogField.INSTANCE.update(pos, level.getSeaLevel(), config.cellWidth);
		FogOpenings.INSTANCE.update(level, pos, config.cellWidth, config.cellHeight);
		FogField.Snapshot map = FogField.INSTANCE.snapshot();
		FogOpenings.Snapshot near = FogOpenings.INSTANCE.snapshot();
		if (near != null && (near.cellWidth() != config.cellWidth || near.cellHeight() != config.cellHeight)) {
			near = null;
		}

		float partialTicks = state.worldPartialTicks;
		float rain = LocalWeather.rainLevel(level, partialTicks);
		float thunder = level.getThunderLevel(partialTicks);
		var probe = minecraft.gameRenderer.mainCamera().attributeProbe();
		float sunAngle = probe.getValue(EnvironmentAttributes.SUN_ANGLE, partialTicks);
		float time = timeOfDay(sunAngle);
		float weather = weather(
			sunAngle, level.getDefaultClockTime(), rain, thunder, LocalWeather.wetness(), LocalWeather.cloudCover(), config.windSpeed
		);
		// Under water, in lava or powder snow, or blinded, the fog outside would make no sense.
		boolean open = camera.fogType != FogType.WATER && camera.fogType != FogType.LAVA && camera.fogType != FogType.POWDER_SNOW
			&& !camera.entityRenderState.doesMobEffectBlockSky;
		float target = open ? weather : 0.0F;
		long now = System.nanoTime();
		float step = Math.min(1.0F, (now - this.lastNanos) / 1.0E9F / EASE_SECONDS);
		this.lastNanos = now;
		this.amount = this.amount < 0.0F || !open ? target : this.amount + (target - this.amount) * step;

		float density = DENSITY * (float) config.fogIntensity * this.amount;
		if (map == null || map.cellWidth() != config.cellWidth || map.wettest() <= 0.0F || density * map.wettest() < 2.0E-4F) {
			this.lastInfo = String.format(
				Locale.ROOT, "skipped time=%.2f weather=%.2f amount=%.2f %s %s", time, weather, this.amount, LocalWeather.debugState(),
				map == null ? "fogmap=none" : map.describe()
			);
			return;
		}

		this.uploadMaps(map, near);
		float thickness = THICKNESS * (0.65F + 0.35F * weather);
		this.writeUniforms(minecraft, config, camera, map, near, pos, density, thickness, reach, rain, sunAngle, partialTicks, state.gameTime);

		RenderTarget main = minecraft.gameRenderer.mainRenderTarget();
		GpuTextureView half = this.halfTarget(main);
		var encoder = RenderSystem.getDevice().createCommandEncoder();
		var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
		boolean timed = NimbusCloudRenderer.profiling;
		// The walk, at half resolution: a quarter of the pixels.
		RenderPassDescriptor walk = RenderPassDescriptor.builder(() -> "Nimbus volumetric fog").withColorAttachment(half, Optional.of(CLEAR)).build();
		try (RenderPass pass = encoder.createRenderPass(walk)) {
			RenderSystem.bindDefaultUniforms(pass);
			pass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.VOLUMETRIC_FOG));
			pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy()));
			pass.setUniform("FogInfo", this.ubo.currentBuffer());
			pass.setUniform("DepthSampler", main.getDepthTextureView(), nearest);
			pass.setUniform("FogColumns", this.columns.view, nearest);
			pass.setUniform("FogOpenings", this.openings.view, nearest);
			pass.setUniform("FogNoise", this.noise.view, RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR));
			if (timed) this.gpuTimer.begin(pass);
			pass.draw(3, 1, 0, 0);
			if (timed) this.gpuTimer.mark(pass, 0);
		}

		// Up to the screen, over the frame.
		RenderPassDescriptor blend = RenderPassDescriptor.builder(() -> "Nimbus volumetric fog (upsample)").withColorAttachment(main.getColorTextureView()).build();
		try (RenderPass pass = encoder.createRenderPass(blend)) {
			RenderSystem.bindDefaultUniforms(pass);
			pass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.FOG_UPSAMPLE));
			pass.setUniform("FogInfo", this.ubo.currentBuffer());
			pass.setUniform("DepthSampler", main.getDepthTextureView(), nearest);
			pass.setUniform("FogHalf", half, nearest);
			pass.draw(3, 1, 0, 0);
			if (timed) this.gpuTimer.mark(pass, 1);
		}

		this.drawnThisFrame = true;
		this.lastInfo = String.format(
			Locale.ROOT, "drawn time=%.2f weather=%.2f amount=%.2f density=%.4f thick=%.0f %s %s %s/%dms", time, weather, this.amount, density, thickness,
			LocalWeather.debugState(), map.describe(),
			near == null ? "openings=none" : near.describe(), FogOpenings.INSTANCE.lastBuildMillis()
		);
	}

	/**
	 * How much fog the weather brings, 0..1, at any hour. The parts add up like layers of haze (each
	 * covers part of what the others leave):
	 * <ul>
	 *   <li><b>radiation fog</b>: the ground cools under a clear night sky and the air above it fogs
	 *   up, most at dawn; the morning sun burns it off. Clouds keep the ground warmer (less of it), wind
	 *   stirs it away, and some mornings are foggier than others;</li>
	 *   <li><b>mist</b>: damp air, while it rains and for a few game hours after, at any hour; a sunny
	 *   sky dries it out faster;</li>
	 *   <li><b>grey sky</b>: under a full cover the sun never burns the fog off;</li>
	 *   <li><b>foggy days</b>: about one day in four the fog lingers all day long.</li>
	 * </ul>
	 * Everything follows the world's clock and weather, so every player sees the same foggy days.
	 */
	static float weather(float sunAngle, long clock, float rain, float thunder, float wetness, float cover, double windSpeed) {
		float clear = 1.0F - Math.clamp(cover, 0.0F, 1.0F);
		float sunUp = (float) Math.clamp(Math.cos(Math.toRadians(sunAngle)) * 2.5, 0.0, 1.0);
		float calm = 1.0F - 0.6F * smoothstep(1.5F, 4.0F, (float) windSpeed);
		// Days run from noon to noon, so a night and its morning share the same weather.
		double days = (clock - 6000L) / 24000.0;
		long day = (long) Math.floor(days);
		float f = (float) (days - day);
		f = f * f * (3.0F - 2.0F * f);
		float foggyDay = lerp(f, smoothstep(0.62F, 0.92F, dayHash(day, 1)), smoothstep(0.62F, 0.92F, dayHash(day + 1, 1)));
		float morning = lerp(f, 0.75F + 0.5F * dayHash(day, 2), 0.75F + 0.5F * dayHash(day + 1, 2));

		float radiation = timeOfDay(sunAngle) * (0.6F + 0.4F * clear) * calm * Math.min(1.25F, morning + 0.4F * foggyDay);
		float damp = Math.max(wetness, rain) * (0.6F - 0.3F * sunUp * clear);
		float grey = (1.0F - clear) * (1.0F - clear) * (0.15F + 0.25F * foggyDay);
		float lingering = foggyDay * (0.3F + 0.2F * (1.0F - clear) + 0.15F * (1.0F - sunUp)) * calm;
		float none = (1.0F - Math.min(1.0F, radiation)) * (1.0F - damp) * (1.0F - grey) * (1.0F - lingering);
		return Math.min(1.0F, 1.0F - none + thunder * 0.05F);
	}

	private static float dayHash(long day, int salt) {
		long h = day * 0x9E3779B97F4A7C15L + salt * 0xC2B2AE3D27D4EB4FL;
		h = (h ^ (h >>> 31)) * 0xBF58476D1CE4E5B9L;
		h ^= h >>> 29;
		return (h >>> 40) / (float) (1L << 24);
	}

	private static float lerp(float t, float a, float b) {
		return a + (b - a) * t;
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.clamp((x - edge0) / (edge1 - edge0), 0.0F, 1.0F);
		return t * t * (3.0F - 2.0F * t);
	}

	/**
	 * How much radiation fog the hour brings, 0..1, from the sun's angle (0 at noon, 90 at sunset, 270 at
	 * sunrise): thickest just before and at sunrise, burning off through the morning.
	 */
	static float timeOfDay(float sunAngleDegrees) {
		double hours = ((12.0 + sunAngleDegrees / 15.0) % 24.0 + 24.0) % 24.0;
		double at = hours / 2.0;
		int i = Math.min(DAY_CURVE.length - 2, (int) Math.floor(at));
		double t = at - i;
		t = t * t * (3.0 - 2.0 * t);
		return (float) (DAY_CURVE[i] + (DAY_CURVE[i + 1] - DAY_CURVE[i]) * t);
	}

	private void uploadMaps(FogField.Snapshot map, FogOpenings.@Nullable Snapshot near) {
		this.columns.upload(map.side(), map.side(), map.serial(), buffer -> {
			buffer.asShortBuffer().put(map.columns());
			buffer.position(map.columns().length * 2);
		});
		if (near != null) {
			this.openings.upload(near.side(), near.side() * near.layers(), near.serial(), buffer -> buffer.put(near.open()));
		} else if (this.openings.texture == null) {
			// Bound even when there is no box yet: every pipeline input needs a texture.
			this.openings.upload(4, 4, -2, buffer -> buffer.put(new byte[16]));
		}

		this.noise.upload(NOISE_SIDE, NOISE_SIDE, 0, buffer -> buffer.put(noiseTexels()));
	}

	/**
	 * Smooth value noise that tiles over the texture: 64-block and 16-block features, 0..255. Sampled
	 * at each voxel column's centre, so it stays blocky; drifting with the wind, so banks come and go.
	 */
	private static byte[] noiseTexels() {
		byte[] out = new byte[NOISE_SIDE * NOISE_SIDE];
		for (int j = 0; j < NOISE_SIDE; j++) {
			for (int i = 0; i < NOISE_SIDE; i++) {
				double coarse = valueNoise(i / 8.0, j / 8.0, NOISE_SIDE / 8, 0x51ED);
				double fine = valueNoise(i / 2.0, j / 2.0, NOISE_SIDE / 2, 0xF06);
				out[i + j * NOISE_SIDE] = (byte) Math.round((coarse * 0.65 + fine * 0.35) * 255.0);
			}
		}

		return out;
	}

	private static double valueNoise(double x, double z, int period, int seed) {
		int i = (int) Math.floor(x);
		int j = (int) Math.floor(z);
		double fx = x - i;
		double fz = z - j;
		fx = fx * fx * (3.0 - 2.0 * fx);
		fz = fz * fz * (3.0 - 2.0 * fz);
		double a = lattice(i, j, period, seed);
		double b = lattice(i + 1, j, period, seed);
		double c = lattice(i, j + 1, period, seed);
		double d = lattice(i + 1, j + 1, period, seed);
		return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fz;
	}

	private static double lattice(int i, int j, int period, int seed) {
		int h = Math.floorMod(i, period) * 0x8DA6B343 ^ Math.floorMod(j, period) * 0xD8163841 ^ seed * 0x2C1B3C6D;
		h = (h ^ (h >>> 15)) * 0x2C1B3C6D;
		h ^= h >>> 12;
		return (h & 0xFFFF) / 65535.0;
	}

	private void writeUniforms(
		Minecraft minecraft, NimbusConfig config, CameraRenderState camera, FogField.Snapshot map, FogOpenings.@Nullable Snapshot near, Vec3 pos,
		float density, float thickness, int reach, float rain, float sunAngle, float partialTicks, long gameTime
	) {
		if (this.ubo == null) {
			this.ubo = new MappableRingBuffer(() -> "Nimbus fog UBO", USAGE_UBO, UBO_SIZE);
		}

		this.ubo.rotate();
		NimbusCloudRenderer.LightState light = NimbusCloudRenderer.computeLight(minecraft, config.sunLighting, partialTicks, rain);
		// The game's fog colour, a little greyer and lighter: fog is water, it whitens what it hides.
		Vector4f fog = camera.fogData.color;
		float luma = 0.3F * fog.x() + 0.59F * fog.y() + 0.11F * fog.z();
		Vector3f ambient = new Vector3f(fog.x(), fog.y(), fog.z()).lerp(new Vector3f(luma), 0.45F).mul(1.08F);
		// Sunlight scattered forwards: warm white, sunrise colours low in the sky, pale blue under the moon.
		Vector3f sun = new Vector3f(1.0F, 0.94F, 0.84F);
		Vector4f sunset = light.sunset();
		sun.lerp(new Vector3f(sunset.x(), sunset.y(), sunset.z()), Math.min(1.0F, sunset.w()) * 0.8F);
		if (Math.cos(Math.toRadians(sunAngle)) < -0.15) {
			sun.set(0.55F, 0.65F, 0.85F);
		}

		sun.mul(light.strength() * 0.45F);

		double seconds = (gameTime + (double) partialTicks) / 20.0;
		double windAngle = Math.toRadians(config.windDirection);
		double drift = config.windSpeed * DRIFT * seconds;
		double period = NOISE_SIDE * NOISE_TEXEL;
		float noiseX = (float) floorMod(map.originX() - Math.cos(windAngle) * drift, period);
		float noiseZ = (float) floorMod(map.originZ() - Math.sin(windAngle) * drift, period);
		int cw = map.cellWidth();
		float camY = (float) pos.y;
		float lowest = Math.min(map.lowest(), near == null ? Float.MAX_VALUE : near.layer() * (float) near.cellHeight());
		float maxAlpha = MAX_ALPHA * (float) config.opacity;
		RenderTarget main = minecraft.gameRenderer.mainRenderTarget();
		try (GpuBufferSlice.MappedView view = this.ubo.currentBuffer().map(false, true)) {
			Std140Builder.intoBuffer(view.data())
				.putVec4(RenderSystem.getDevice().getDeviceInfo().isZZeroToOne() ? 1.0F : 0.0F, reach, maxAlpha, 6.0F)
				.putVec4((float) (pos.x - map.originX()), camY, (float) (pos.z - map.originZ()), 0.0F)
				.putVec4(cw, config.cellHeight, map.side(), thickness)
				.putVec4(density, lowest - camY - 1.0F, map.highest() + thickness * 1.5F - camY, 0.0F)
				.putVec4(noiseX, noiseZ, Math.floorDiv(map.originX(), cw), Math.floorDiv(map.originZ(), cw))
				.putVec4(
					near == null ? 0.0F : near.cellX(), near == null ? 0.0F : near.layer(), near == null ? 0.0F : near.cellZ(),
					near == null ? 0.0F : near.side()
				)
				.putVec4(near == null ? 0.0F : near.layers(), (main.width + 1) / 2, (main.height + 1) / 2, 0.0F)
				.putVec4(Math.min(1.0F, ambient.x()), Math.min(1.0F, ambient.y()), Math.min(1.0F, ambient.z()), 0.0F)
				.putVec4(sun.x(), sun.y(), sun.z(), 0.55F)
				.putVec4(light.dirX(), light.dirY(), light.dirZ(), 0.0F);
		}
	}

	/** The half-size target for the walk, (re)made to fit the screen. */
	private GpuTextureView halfTarget(RenderTarget main) {
		int width = Math.max(1, (main.width + 1) / 2);
		int height = Math.max(1, (main.height + 1) / 2);
		if (this.half == null || this.half.getWidth(0) != width || this.half.getHeight(0) != height) {
			this.closeHalf();
			int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING;
			this.half = RenderSystem.getDevice().createTexture(() -> "Nimbus fog (half size)", usage, GpuFormat.RGBA8_UNORM, width, height, 1, 1);
			this.halfView = RenderSystem.getDevice().createTextureView(this.half);
		}

		return this.halfView;
	}

	private void closeHalf() {
		if (this.halfView != null) {
			this.halfView.close();
			this.halfView = null;
		}

		if (this.half != null) {
			this.half.close();
			this.half = null;
		}
	}

	private static double floorMod(double v, double m) {
		return ((v % m) + m) % m;
	}

	/** Debugging aid: what the fog did last frame. */
	public String debugState() {
		return (this.drawnThisFrame ? "fog " : "fog(off) ") + this.lastInfo;
	}

	/** Debugging aid: GPU time of the fog pass (needs {@link NimbusCloudRenderer#profiling}). */
	public String timings() {
		return "fog " + this.gpuTimer.describe();
	}

	private void release() {
		this.closeHalf();
		this.columns.close();
		this.openings.close();
		this.noise.close();
		if (this.ubo != null) {
			this.ubo.close();
			this.ubo = null;
		}

		this.amount = -1.0F;
		AridityMap.INSTANCE.requestFog(0);
		FogField.INSTANCE.reset();
		FogOpenings.INSTANCE.reset();
	}

	@Override
	public void close() {
		this.release();
		this.gpuTimer.close();
	}
}
