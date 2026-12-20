package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.cloud.CloudMesher;
import dev.nimbusclouds.client.cloud.CloudShape;
import dev.nimbusclouds.client.cloud.FlowGrid;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Shadows of the low clouds and the giant storms on the ground. Vanilla's terrain shader cannot be
 * extended (and Sodium replaces it anyway), so this works on the finished picture: after the opaque
 * world is drawn, one full-screen pass reads the depth of every pixel, finds where it is in the
 * world, follows the light from there up to the clouds and darkens it by how much cloud is in the
 * way. Terrain, mobs and buildings all get the same shadow, whatever drew them: vanilla, Sodium, or
 * Voxy (which writes its distant terrain into the game's depth). Distant Horizons keeps its own depth,
 * so the same pass runs once more on its picture before it joins the game's ({@code DistantHorizonsShadows}).
 *
 * <p>How much cloud is in the way comes from maps of the sky around the camera: on a plane at the
 * base of the low clouds, each texel holds how much light a ray from there towards the sun loses in
 * the voxels above it. Marching those rays through every voxel layer is far too slow for the render
 * thread, so a background thread rebuilds the maps a few times a second; between rebuilds the
 * shader slides them with the wind. Each pixel only has to walk along the light to that plane.
 * A fine map (4 blocks per texel) covers the render distance; with Voxy or Distant Horizons a coarse
 * one, built from the distant cloud meshes too, carries the shadows out to their terrain.
 *
 * <p>Visual only: light levels, mob spawning and everything else in the game are untouched.
 */
final class CloudShadows implements AutoCloseable {
	private static final Logger LOGGER = LogUtils.getLogger();
	/** Blocks per texel of the fine map: the clouds' default voxel width, so their edges stay sharp enough. */
	private static final double NEAR_TEXEL = 4.0;
	/** Smallest and largest map, in texels per side; in between the fine one covers the render distance. */
	private static final int MIN_SIDE = 128;
	private static final int MAX_SIDE = 512;
	/** Margin around the terrain's reach, in blocks: a map fades out over its last texels. */
	private static final int MARGIN_BLOCKS = 96;
	/** A new fine map is started this often (the previous one must have finished); the coarse one less often. */
	private static final long NEAR_REBUILD_NANOS = 250_000_000L;
	private static final long FAR_REBUILD_NANOS = 1_000_000_000L;
	/** How much of the light a whole, thick cloud takes away from the ground in full daylight. */
	private static final float DEPTH = 0.45F;
	/** Weights of the blur that softens the shadow's edges (a five-texel penumbra). */
	private static final float[] BLUR = {1.0F / 9.0F, 2.0F / 9.0F, 3.0F / 9.0F, 2.0F / 9.0F, 1.0F / 9.0F};
	private static final int USAGE_UBO = 2 | 128;
	private static final int USAGE_TEXEL = 2 | 256;
	private static final int UBO_SIZE = 11 * 16;

	/**
	 * One level of clouds, as the renderer drew it this frame.
	 *
	 * @param offsetX    cloud space minus world space near the camera, in blocks (see the renderer's layers)
	 * @param flowX      how far the local wind at the camera has carried the columns since the mesh was built
	 * @param sinceBuild seconds since the mesh's wind step began: every column has moved by its own wind that long
	 * @param opacity    the level's opacity: thin or see-through levels cast lighter shadows
	 */
	record Source(
		CloudMesher.Mesh mesh, double offsetX, double offsetZ, double base, float flowX, float flowZ, float sinceBuild, float opacity
	) {
	}

	/** What a map is built from: copied on the render thread, read on the worker. */
	private record Request(
		Source[] sources, double planeY, float dirX, float dirY, float dirZ, double originX, double originZ, int side, double texel, double driftX,
		double driftZ
	) {
	}

	/**
	 * A finished map: how much each texel darkens the ground, 0..255.
	 *
	 * @param originX corner of the map on its plane, in world blocks, when it was built
	 * @param driftX  where cloud space sat relative to the world then (it moves with the wind)
	 */
	private record ShadowMap(
		byte[] shade, int side, double texel, double planeY, float dirX, float dirY, float dirZ, double originX, double originZ, double driftX,
		double driftZ
	) {
	}

	/** One map with its build in progress and its buffer on the GPU. */
	private final class Level {
		final String name;
		final long rebuildNanos;
		@Nullable CompletableFuture<ShadowMap> pending;
		@Nullable ShadowMap map;
		@Nullable MappableRingBuffer buffer;
		/**
		 * The map before {@link #map}, still on the GPU: the shader fades from it to the new one over a
		 * rebuild interval, so the shadows glide on instead of stepping a few times a second.
		 */
		@Nullable ShadowMap previousMap;
		@Nullable MappableRingBuffer previousBuffer;
		long uploadNanos;
		long lastRequestNanos;
		volatile long buildMicros;

		Level(String name, long rebuildNanos) {
			this.name = name;
			this.rebuildNanos = rebuildNanos;
		}

		/** Picks up a finished map; false if its build failed. */
		boolean collect() {
			if (this.pending == null || !this.pending.isDone()) {
				return true;
			}

			CompletableFuture<ShadowMap> done = this.pending;
			this.pending = null;
			try {
				this.upload(done.join());
				return true;
			} catch (CompletionException e) {
				LOGGER.error("Nimbus Clouds could not build the cloud shadows; they stay off for this session", e);
				return false;
			}
		}

		/** Starts a new map around the camera when the last one is old enough and nothing is being built. */
		void request(Source[] sources, double planeY, float dirX, float dirY, float dirZ, Vec3 camera, double driftX, double driftZ, int side, double texel) {
			long now = System.nanoTime();
			if (this.pending != null || now - this.lastRequestNanos < this.rebuildNanos) {
				return;
			}

			this.lastRequestNanos = now;
			// Centre the map where the ground around the camera takes its shadows from: up the light, at the plane.
			double reach = side * texel * 0.25;
			double shiftX = Math.max(-reach, Math.min(reach, dirX / dirY * (planeY - camera.y)));
			double shiftZ = Math.max(-reach, Math.min(reach, dirZ / dirY * (planeY - camera.y)));
			// Texels on a grid fixed in cloud space: the clouds' edges land on the same texels in every map, so
			// one map hands over to the next without shimmering.
			double originX = Math.floor((camera.x + shiftX - side * texel / 2.0 + driftX) / texel) * texel - driftX;
			double originZ = Math.floor((camera.z + shiftZ - side * texel / 2.0 + driftZ) / texel) * texel - driftZ;
			Request request = new Request(sources, planeY, dirX, dirY, dirZ, originX, originZ, side, texel, driftX, driftZ);
			this.pending = CompletableFuture.supplyAsync(() -> {
				long start = System.nanoTime();
				ShadowMap built = build(request);
				this.buildMicros = (System.nanoTime() - start) / 1_000L;
				return built;
			}, CloudShadows.this.worker);
		}

		private void upload(ShadowMap map) {
			// The two buffers take turns: the one written now held the map before the previous one.
			MappableRingBuffer spare = this.previousBuffer;
			this.previousBuffer = this.buffer;
			this.previousMap = this.map;
			int bytes = map.side() * map.side();
			if (spare != null && spare.size() < bytes) {
				spare.close();
				spare = null;
			}

			if (spare == null) {
				spare = new MappableRingBuffer(() -> "Nimbus cloud shadows (" + this.name + ")", USAGE_TEXEL, bytes);
			}

			spare.rotate();
			try (GpuBufferSlice.MappedView view = spare.currentBuffer().map(false, true)) {
				ByteBuffer data = view.data();
				data.put(map.shade(), 0, bytes);
			}

			this.buffer = spare;
			this.map = map;
			this.uploadNanos = System.nanoTime();
		}

		/** How far the fade from the previous map to the current one has come, 0..1 (1: no previous map). */
		float blend() {
			if (this.previousMap == null || this.previousBuffer == null) {
				return 1.0F;
			}

			float t = (System.nanoTime() - this.uploadNanos) / (float) this.rebuildNanos;
			return Math.max(0.0F, Math.min(1.0F, t));
		}

		/** The shader's vector for this map: corner relative to the camera (moved with the wind since the build), texel size, side (0 = none). */
		float[] uniform(double cameraX, double cameraZ, double driftX, double driftZ) {
			return uniform(this.map, cameraX, cameraZ, driftX, driftZ);
		}

		/** The same for the previous map (side 0 once the fade is over or without one). */
		float[] previousUniform(double cameraX, double cameraZ, double driftX, double driftZ) {
			return this.blend() >= 1.0F ? new float[4] : uniform(this.previousMap, cameraX, cameraZ, driftX, driftZ);
		}

		private static float[] uniform(@Nullable ShadowMap map, double cameraX, double cameraZ, double driftX, double driftZ) {
			if (map == null) {
				return new float[4];
			}

			return new float[]{
				(float) (map.originX() + (map.driftX() - driftX) - cameraX), (float) (map.originZ() + (map.driftZ() - driftZ) - cameraZ), (float) map.texel(),
				map.side()
			};
		}

		String describe() {
			ShadowMap map = this.map;
			return map == null ? this.name + ":none" : String.format(Locale.ROOT, "%s:%d@%.0fb/%dus", this.name, map.side(), map.texel(), this.buildMicros);
		}

		void release() {
			if (this.pending != null) {
				this.pending.cancel(false);
				this.pending = null;
			}

			this.map = null;
			this.previousMap = null;
			this.lastRequestNanos = 0L;
			if (this.buffer != null) {
				this.buffer.close();
				this.buffer = null;
			}

			if (this.previousBuffer != null) {
				this.previousBuffer.close();
				this.previousBuffer = null;
			}
		}
	}

	/** How strongly the game's light map adds sky and block light this frame (it adds them, then clips at full). */
	static volatile float lightmapSky = 1.0F;
	static volatile float lightmapBlock = 1.4F;

	private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "Nimbus cloud shadows");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY);
		return thread;
	});
	/**
	 * The game's depth where nothing was drawn (its depth is reversed: 0 is the far plane). Those pixels
	 * are the sky and take no shadow.
	 */
	private static final float GAME_EMPTY_DEPTH = 0.0F;

	/** Where each block column is open to the sky: only there do the shadows fall (see SkyHeights). */
	private final SkyHeights skyHeights = new SkyHeights();
	/** The game's sky and block light around the camera: the shadow takes away only the sky's share (see LightVolume). */
	private final LightVolume lightVolume = new LightVolume();
	private final Level near = new Level("near", NEAR_REBUILD_NANOS);
	private final Level far = new Level("far", FAR_REBUILD_NANOS);
	/** Debugging aid: GPU time of the pass over the game's picture and over Distant Horizons'. */
	private final GpuTimer timer = new GpuTimer("shadows");
	private final GpuTimer dhTimer = new GpuTimer("shadows_dh");
	private @Nullable MappableRingBuffer ubo;
	/** The projection for a pass that does not use the game's (Distant Horizons'). */
	private @Nullable MappableRingBuffer projection;
	/** Smallest texel buffer, bound in place of a missing map: the pipeline expects one. */
	private @Nullable MappableRingBuffer empty;
	/** A build threw: no more shadows this session, the clouds carry on. */
	private boolean broken;
	/** Prepared this frame and not drawn into the game's picture yet. */
	private boolean drawPending;
	/** The last prepare left shadows to draw (Distant Horizons draws them at its own moment of the frame). */
	private boolean ready;
	private float strength;
	private double cameraY;
	private double driftX;
	private double driftZ;
	private float skySlope;
	private float skyFlat;
	private float[] terrain = new float[4];
	/** The clouds of the last frame, for {@link #writeDebugMap}. */
	private Source[] lastSources = new Source[0];

	/**
	 * Brings the maps up to date for this frame: picks up finished ones, starts the next ones when due.
	 *
	 * @param enabled     the setting is on and nothing (a shader pack) stands in the way
	 * @param nearSources the detailed low clouds and the giant storms
	 * @param farSources  the same plus the distant rings of low clouds, for the coarse map
	 * @param planeY      world height of the maps' plane: the base of the low clouds
	 * @param dirX        direction towards the sun or the moon
	 * @param light       how strong direct light is, 0..1 (0 at night without a moon, low in rain)
	 * @param driftX      where cloud space sits relative to the world now (it moves with the wind)
	 * @param viewBlocks  how far the game's own terrain reaches, in blocks
	 * @param farBlocks   how far Voxy's or Distant Horizons' terrain reaches (0 = neither)
	 * @param terrain     the TerrainCut vector of the terrain heights bound with the shadows
	 */
	void prepare(
		boolean enabled, Source[] nearSources, Source[] farSources, double planeY, float dirX, float dirY, float dirZ, float light, Vec3 camera,
		double driftX, double driftZ, int viewBlocks, int farBlocks, float skySlope, float skyFlat, float[] terrain
	) {
		this.drawPending = false;
		this.ready = false;
		this.lastSources = nearSources;
		if (!enabled || this.broken) {
			this.release();
			return;
		}

		if (!this.near.collect() || !this.far.collect()) {
			this.broken = true;
			this.release();
			return;
		}

		// Shadows fade away as the sun nears the horizon: they stretch out of the map and the light dims anyway.
		float strength = DEPTH * light * smoothstep(0.08F, 0.3F, dirY);
		if (strength <= 0.003F || nearSources.length == 0 && farSources.length == 0) {
			return;
		}

		this.skyHeights.update(camera, viewBlocks);
		this.lightVolume.update(camera);
		int nearSide = sideFor(viewBlocks, NEAR_TEXEL);
		this.near.request(nearSources, planeY, dirX, dirY, dirZ, camera, driftX, driftZ, nearSide, NEAR_TEXEL);
		// The coarse map only where the fine one does not reach: Voxy's or Distant Horizons' terrain.
		if (farBlocks > nearSide * NEAR_TEXEL / 2.0 - MARGIN_BLOCKS) {
			double texel = Math.max(NEAR_TEXEL * 4.0, Math.ceil(2.0 * (farBlocks + MARGIN_BLOCKS) / MAX_SIDE / NEAR_TEXEL) * NEAR_TEXEL);
			this.far.request(farSources, planeY, dirX, dirY, dirZ, camera, driftX, driftZ, sideFor(farBlocks, texel), texel);
		} else if (this.far.map != null) {
			this.far.release();
		}

		if (this.near.map == null && this.far.map == null) {
			return;
		}

		this.strength = strength;
		this.cameraY = camera.y;
		this.driftX = driftX;
		this.driftZ = driftZ;
		this.skySlope = skySlope;
		this.skyFlat = skyFlat;
		this.terrain = terrain;
		this.drawPending = true;
		this.ready = true;
	}

	/** Shadows are waiting to be drawn into the game's picture this frame. */
	boolean pending() {
		return this.drawPending;
	}

	private static int sideFor(int blocks, double texel) {
		return Math.max(MIN_SIDE, Math.min(MAX_SIDE, (int) Math.ceil(2.0 * (blocks + MARGIN_BLOCKS) / texel / 16.0) * 16));
	}

	/**
	 * Darkens what has been drawn so far into the game's picture under the clouds: once per frame, after
	 * the opaque world and before what should not be shaded (with improved transparency), or at the end.
	 * Returns whether shadows were drawn.
	 */
	boolean render(RenderTarget target, GpuBuffer terrainHeights) {
		GpuTextureView depth = target.getDepthTextureView();
		if (!this.drawPending || depth == null) {
			return false;
		}

		this.drawPending = false;
		Vec3 camera = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainCamera().position();
		boolean zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		this.draw(target.getColorTextureView(), depth, camera, null, RenderSystem.getModelViewMatrixCopy(), zeroToOne, GAME_EMPTY_DEPTH, true, terrainHeights);
		return true;
	}

	/**
	 * The same over a shader pack's finished frame, at the start of the hand's pass: the world's depth
	 * is still there and the level projection still bound, but the camera rotation has already been
	 * taken off the model-view stack. The pack's own fog has been applied.
	 */
	void renderOverPack(RenderTarget target, Matrix4fc viewRotation, GpuBuffer terrainHeights) {
		GpuTextureView depth = target.getDepthTextureView();
		if (!this.drawPending || depth == null) {
			return;
		}

		this.drawPending = false;
		Vec3 camera = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainCamera().position();
		boolean zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		this.draw(target.getColorTextureView(), depth, camera, null, viewRotation, zeroToOne, GAME_EMPTY_DEPTH, false, terrainHeights);
	}

	/**
	 * The same over another renderer's picture of the world (Distant Horizons' terrain, before it joins
	 * the game's), with that renderer's depth and matrices. Its own fog has already been applied.
	 *
	 * @param emptyDepth depth of pixels nothing was drawn to (1, or 0 with reversed depth)
	 */
	void renderOver(GpuTextureView color, GpuTextureView depth, Matrix4fc projection, Matrix4fc modelView, boolean zeroToOne, float emptyDepth, GpuBuffer terrainHeights) {
		if (!this.ready) {
			return;
		}

		Vec3 camera = net.minecraft.client.Minecraft.getInstance().gameRenderer.mainCamera().position();
		this.draw(color, depth, camera, projection, modelView, zeroToOne, emptyDepth, false, terrainHeights);
	}

	private void draw(
		GpuTextureView color, GpuTextureView depth, Vec3 camera, @Nullable Matrix4fc projection, Matrix4fc modelView, boolean zeroToOne, float emptyDepth,
		boolean vanillaFog, GpuBuffer terrainHeights
	) {
		ShadowMap map = this.near.map != null ? this.near.map : this.far.map;
		if (map == null) {
			return;
		}

		if (this.ubo == null) {
			this.ubo = new MappableRingBuffer(() -> "Nimbus cloud shadows UBO", USAGE_UBO, UBO_SIZE);
		}

		float[] nearMap = this.near.uniform(camera.x, camera.z, this.driftX, this.driftZ);
		float[] farMap = this.far.uniform(camera.x, camera.z, this.driftX, this.driftZ);
		float[] nearBefore = this.near.previousUniform(camera.x, camera.z, this.driftX, this.driftZ);
		float[] farBefore = this.far.previousUniform(camera.x, camera.z, this.driftX, this.driftZ);
		float[] sky = this.skyHeights.uniform(camera);
		float[] lightBox = this.lightVolume.uniform(camera);
		// The camera's height from the last prepare: what moved since then is a frame's worth at most.
		float planeY = (float) (map.planeY() - this.cameraY);
		this.ubo.rotate();
		try (GpuBufferSlice.MappedView view = this.ubo.currentBuffer().map(false, true)) {
			Std140Builder.intoBuffer(view.data())
				.putVec4(nearMap[0], nearMap[1], nearMap[2], nearMap[3])
				.putVec4(farMap[0], farMap[1], farMap[2], farMap[3])
				.putVec4(map.dirX(), map.dirY(), map.dirZ(), this.strength)
				// Nothing at or above the cloud base is shaded: that is the clouds themselves.
				.putVec4(planeY, planeY - 2.0F, this.skySlope, this.skyFlat)
				.putVec4(this.terrain[0], this.terrain[1], this.terrain[2], this.terrain[3])
				.putVec4(zeroToOne ? 1.0F : 0.0F, emptyDepth, vanillaFog ? 1.0F : 0.0F, 0.0F)
				.putVec4(nearBefore[0], nearBefore[1], nearBefore[2], nearBefore[3])
				.putVec4(farBefore[0], farBefore[1], farBefore[2], farBefore[3])
				.putVec4(this.near.blend(), this.far.blend(), lightmapSky, lightmapBlock)
				.putVec4(sky[0], sky[1], sky[2], sky[3])
				.putVec4(lightBox[0], lightBox[1], lightBox[2], lightBox[3]);
		}

		GpuBuffer projectionBuffer = null;
		if (projection != null) {
			if (this.projection == null) {
				this.projection = new MappableRingBuffer(() -> "Nimbus cloud shadows projection", USAGE_UBO, 64);
			}

			this.projection.rotate();
			try (GpuBufferSlice.MappedView view = this.projection.currentBuffer().map(false, true)) {
				Std140Builder.intoBuffer(view.data()).putMat4f(new Matrix4f(projection));
			}

			projectionBuffer = this.projection.currentBuffer();
		}

		try (RenderPass renderPass = RenderSystem.getDevice()
				.createCommandEncoder()
				.createRenderPass(() -> "Nimbus cloud shadows", RenderPassLayouts.COLOR_ONLY, color, Optional.empty(), null, OptionalDouble.empty())) {
			GpuTimer timer = vanillaFog ? this.timer : this.dhTimer;
			boolean timed = NimbusCloudRenderer.profiling;
			if (timed) timer.begin(renderPass);
			RenderSystem.bindDefaultUniforms(renderPass);
			if (projectionBuffer != null) {
				renderPass.setUniform("Projection", projectionBuffer);
			}

			renderPass.setPipeline(RenderSystem.getCompiledPipeline(NimbusPipelines.CLOUD_SHADOWS, renderPass.activeSubpass()));
			renderPass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(new Matrix4f(modelView)));
			renderPass.setUniform("DepthSampler", depth, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
			renderPass.setUniform("CloudShadowInfo", this.ubo.currentBuffer());
			renderPass.setUniform("CloudShadowMap", this.texels(this.near));
			renderPass.setUniform("CloudShadowFar", this.texels(this.far));
			renderPass.setUniform("CloudShadowMapBefore", this.previousTexels(this.near));
			renderPass.setUniform("CloudShadowFarBefore", this.previousTexels(this.far));
			renderPass.setUniform("SkyHeights", this.skyHeights.buffer());
			GpuBuffer light = this.lightVolume.buffer();
			renderPass.setUniform("LightVolume", light != null ? light : this.texels(null));
			renderPass.setUniform("CloudTerrain", terrainHeights);
			renderPass.draw(3, 1, 0, 0);
			if (timed) timer.mark(renderPass, 0);
		}
	}

	/** Debugging aid: GPU time of the passes (needs {@link NimbusCloudRenderer#profiling}). */
	String timings() {
		return this.timer.describe() + " " + this.dhTimer.describe();
	}

	private GpuBuffer previousTexels(Level level) {
		if (level.blend() < 1.0F && level.previousBuffer != null) {
			return level.previousBuffer.currentBuffer();
		}

		return this.texels(null);
	}

	private GpuBuffer texels(@Nullable Level level) {
		if (level != null && level.map != null && level.buffer != null) {
			return level.buffer.currentBuffer();
		}

		if (this.empty == null) {
			this.empty = new MappableRingBuffer(() -> "Nimbus cloud shadows (none)", USAGE_TEXEL, 64);
		}

		return this.empty.currentBuffer();
	}

	/**
	 * The map: for each texel on the plane, the light a ray towards the sun loses in every voxel it
	 * crosses (about 30% per 4 blocks of cloud, less for see-through levels), then blurred.
	 */
	private static ShadowMap build(Request request) {
		int side = request.side();
		double texel = request.texel();
		// Optical depth (minus the log of the light let through), summed over the levels.
		float[] depth = new float[side * side];
		double[] flow = new double[5];
		for (Source source : request.sources()) {
			CloudMesher.Mesh mesh = source.mesh();
			CloudShape shape = mesh.shape();
			int cw = shape.cellWidth();
			int ch = shape.cellHeight();
			int layers = shape.layers();
			float perVoxel = (float) (-Math.log(0.7) * ch / 4.0 * source.opacity());
			// Where the ray towards the sun crosses the middle of each voxel layer, relative to its start on the plane.
			double[] alongX = new double[layers];
			double[] alongZ = new double[layers];
			double minAlongX = 0.0;
			double maxAlongX = 0.0;
			double minAlongZ = 0.0;
			double maxAlongZ = 0.0;
			for (int y = 0; y < layers; y++) {
				double rise = (source.base() + (y + 0.5) * ch - request.planeY()) / request.dirY();
				alongX[y] = request.dirX() * rise;
				alongZ[y] = request.dirZ() * rise;
				minAlongX = Math.min(minAlongX, alongX[y]);
				maxAlongX = Math.max(maxAlongX, alongX[y]);
				minAlongZ = Math.min(minAlongZ, alongZ[y]);
				maxAlongZ = Math.max(maxAlongZ, alongZ[y]);
			}

			// Only the texels whose rays can reach this mesh (with room for the local wind).
			double slack = 2.0 * cw + 64.0;
			double meshLowX = (mesh.centerX() - mesh.radius() - 1.0) * cw - source.offsetX() - source.flowX();
			double meshHighX = (mesh.centerX() + mesh.radius() + 2.0) * cw - source.offsetX() - source.flowX();
			double meshLowZ = (mesh.centerZ() - mesh.radius() - 1.0) * cw - source.offsetZ() - source.flowZ();
			double meshHighZ = (mesh.centerZ() + mesh.radius() + 2.0) * cw - source.offsetZ() - source.flowZ();
			int i0 = Math.max(0, (int) Math.floor((meshLowX - maxAlongX - slack - request.originX()) / texel));
			int i1 = Math.min(side - 1, (int) Math.ceil((meshHighX - minAlongX + slack - request.originX()) / texel));
			int j0 = Math.max(0, (int) Math.floor((meshLowZ - maxAlongZ - slack - request.originZ()) / texel));
			int j1 = Math.min(side - 1, (int) Math.ceil((meshHighZ - minAlongZ + slack - request.originZ()) / texel));

			FlowGrid grid = mesh.flow();
			// Over the shape step, voxels that come or go grow and shrink one by one (see the cloud shader);
			// their shadows follow, so a new shape darkens the ground as gradually as it fills the sky.
			float morph = (float) Math.max(0.0, Math.min(1.0, source.sinceBuild() / FlowGrid.STEP_SECONDS));
			for (int j = j0; j <= j1; j++) {
				double worldZ = request.originZ() + (j + 0.5) * texel;
				for (int i = i0; i <= i1; i++) {
					double worldX = request.originX() + (i + 0.5) * texel;
					// The same mapping from world to mesh as the cloud shader's, local wind included: each
					// column drifts with the wind where it is, the camera's column with the camera's wind.
					double meshX = worldX + source.offsetX() + source.flowX();
					double meshZ = worldZ + source.offsetZ() + source.flowZ();
					if (grid != null) {
						grid.sample(meshX / cw - mesh.centerX(), meshZ / cw - mesh.centerZ(), flow);
						meshX -= flow[2] * source.sinceBuild();
						meshZ -= flow[3] * source.sinceBuild();
					}

					float filled = 0.0F;
					int lastX = Integer.MIN_VALUE;
					int lastZ = Integer.MIN_VALUE;
					long column = 0L;
					long before = 0L;
					for (int y = 0; y < layers; y++) {
						int cx = (int) Math.floor((meshX + alongX[y]) / cw) - mesh.centerX();
						int cz = (int) Math.floor((meshZ + alongZ[y]) / cw) - mesh.centerZ();
						// High sun: the ray stays in one column for many layers.
						if (cx != lastX || cz != lastZ) {
							// Only the columns the mesh draws: a ring of distant clouds leaves its middle to the detailed mesh.
							boolean covered = mesh.covers(cx, cz);
							column = covered ? mesh.column(cx, cz) : 0L;
							before = covered ? mesh.previousColumn(cx, cz) : 0L;
							lastX = cx;
							lastZ = cz;
						}

						long now = column >>> y & 1L;
						long then = before >>> y & 1L;
						if (now == then) {
							filled += now;
						} else {
							// A shrunken voxel shades a smaller patch, less deeply.
							float g = CloudMesher.Mesh.grown(now != 0L, cx, y, cz, mesh.centerX(), mesh.centerZ(), morph);
							filled += g * g;
						}
					}

					depth[j * side + i] += filled * perVoxel;
				}
			}
		}

		float[] shade = new float[side * side];
		for (int k = 0; k < shade.length; k++) {
			shade[k] = 1.0F - (float) Math.exp(-depth[k]);
		}

		// Soft edges: real clouds are not boxes, and the sun is not a point.
		float[] blurred = blur(blur(shade, side, 1), side, side);
		byte[] bytes = new byte[side * side];
		for (int k = 0; k < bytes.length; k++) {
			bytes[k] = (byte) Math.round(Math.max(0.0F, Math.min(1.0F, blurred[k])) * 255.0F);
		}

		return new ShadowMap(
			bytes, side, texel, request.planeY(), request.dirX(), request.dirY(), request.dirZ(), request.originX(), request.originZ(), request.driftX(),
			request.driftZ()
		);
	}

	/** One pass of {@link #BLUR} along x ({@code stride} 1) or z ({@code stride} side), clamped at the edges. */
	private static float[] blur(float[] in, int side, int stride) {
		float[] out = new float[in.length];
		int reach = BLUR.length / 2;
		for (int j = 0; j < side; j++) {
			for (int i = 0; i < side; i++) {
				int along = stride == 1 ? i : j;
				int k = j * side + i;
				float sum = 0.0F;
				for (int t = -reach; t <= reach; t++) {
					int p = Math.max(0, Math.min(side - 1, along + t));
					sum += BLUR[t + reach] * in[k + (p - along) * stride];
				}

				out[k] = sum;
			}
		}

		return out;
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0F, Math.min(1.0F, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0F - 2.0F * t);
	}

	/**
	 * Debugging aid: a square of the world (one pixel per block) with, on the left, the voxels straight
	 * above each point now (darker: more of them) and, on the right, the shadow there as the shader
	 * reads it on the clouds' plane (fine map). With the sun overhead both should match.
	 */
	void writeDebugMap(java.nio.file.Path file, int worldX0, int worldZ0, int size) throws java.io.IOException {
		ShadowMap map = this.near.map;
		java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(size * 2 + 4, size, java.awt.image.BufferedImage.TYPE_INT_RGB);
		double[] flow = new double[5];
		for (int z = 0; z < size; z++) {
			for (int x = 0; x < size; x++) {
				double worldX = worldX0 + x + 0.5;
				double worldZ = worldZ0 + z + 0.5;
				int filled = 0;
				for (Source source : this.lastSources) {
					CloudMesher.Mesh mesh = source.mesh();
					int cw = mesh.shape().cellWidth();
					double meshX = worldX + source.offsetX() + source.flowX();
					double meshZ = worldZ + source.offsetZ() + source.flowZ();
					if (mesh.flow() != null) {
						mesh.flow().sample(meshX / cw - mesh.centerX(), meshZ / cw - mesh.centerZ(), flow);
						meshX -= flow[2] * source.sinceBuild();
						meshZ -= flow[3] * source.sinceBuild();
					}

					filled += Long.bitCount(mesh.column((int) Math.floor(meshX / cw) - mesh.centerX(), (int) Math.floor(meshZ / cw) - mesh.centerZ()));
				}

				int v = 255 - Math.min(255, filled * 10);
				image.setRGB(x, z, v << 16 | v << 8 | v);
				int shade = 0;
				if (map != null) {
					int i = (int) Math.floor((worldX - map.originX() - (map.driftX() - this.driftX)) / map.texel());
					int j = (int) Math.floor((worldZ - map.originZ() - (map.driftZ() - this.driftZ)) / map.texel());
					if (i >= 0 && j >= 0 && i < map.side() && j < map.side()) {
						shade = map.shade()[j * map.side() + i] & 255;
					}
				}

				image.setRGB(size + 4 + x, z, (255 - shade) * 0x010101);
			}
		}

		javax.imageio.ImageIO.write(image, "png", file.toFile());
	}

	/** For the debug line: each map's size, texel and last build time, and the darkness under a full cloud. */
	String describe() {
		if (this.broken) {
			return "broken";
		}

		return this.near.describe() + "," + this.far.describe() + String.format(Locale.ROOT, "/%.2f", this.strength);
	}

	/** Frees the GPU buffers (the shadows are off); builds under way are dropped. */
	void release() {
		this.drawPending = false;
		this.ready = false;
		this.near.release();
		this.far.release();
		this.skyHeights.close();
		this.lightVolume.close();
		if (this.ubo != null) {
			this.ubo.close();
			this.ubo = null;
		}

		if (this.projection != null) {
			this.projection.close();
			this.projection = null;
		}

		if (this.empty != null) {
			this.empty.close();
			this.empty = null;
		}
	}

	@Override
	public void close() {
		this.release();
		this.timer.close();
		this.dhTimer.close();
	}
}
