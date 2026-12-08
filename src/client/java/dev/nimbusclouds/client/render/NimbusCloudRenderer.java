package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.cloud.CloudMesher;
import dev.nimbusclouds.client.cloud.CloudShape;
import dev.nimbusclouds.client.cloud.FlowGrid;
import dev.nimbusclouds.client.compat.IrisCompat;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.mixin.BiomeManagerAccessor;
import dev.nimbusclouds.client.terrain.TerrainContext;
import dev.nimbusclouds.client.terrain.TerrainGrid;
import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Draws the volumetric clouds in place of vanilla's {@code CloudRenderer}.
 *
 * <p>The mesh is built on a background thread around the camera, in "cloud space" (world
 * space minus the wind drift). Every frame only a small uniform buffer is written with the
 * camera offset, so clouds glide smoothly; the mesh is rebuilt when the camera drifts far
 * from its centre, when the weather or settings change, or when cloud shapes evolve.
 */
public final class NimbusCloudRenderer implements AutoCloseable {
	public static final NimbusCloudRenderer INSTANCE = new NimbusCloudRenderer();

	private static final Logger LOGGER = LogUtils.getLogger();
	private static final int UBO_SIZE = 8 * 16;
	private static final int USAGE_UBO = 2 | 128;
	private static final int USAGE_TEXEL = 2 | 256;
	private static final double REBUILD_DRIFT_BLOCKS = 48.0;
	/** The sun's direction is baked into the mesh (self-shadowing); rebuild when it moves this much. */
	private static final double LIGHT_STEP_DEGREES = 2.0;
	private static final double EVOLUTION_STEP_SECONDS = 10.0;
	/** Newly loaded terrain eases its effect in over this long, so clouds never pop. */
	private static final long TERRAIN_FADE_IN_MILLIS = 20_000L;
	private static final int INSIDE_BYTES = 6 * 27 * CloudMesher.BYTES_PER_FACE;

	private @Nullable MappableRingBuffer ubo;
	private @Nullable MappableRingBuffer meshBuffer;
	private @Nullable MappableRingBuffer insideBuffer;
	private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "Nimbus Clouds mesher");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});

	private CloudMesher.@Nullable Mesh mesh;
	private @Nullable CompletableFuture<CloudMesher.Mesh> pending;
	private int meshFaces;
	private int insideFaces;
	private CloudMesher.@Nullable Mesh insideMesh;
	private int insideX = Integer.MIN_VALUE;
	private int insideY = Integer.MIN_VALUE;
	private int insideZ = Integer.MIN_VALUE;
	private int builtRevision = -1;
	private boolean failed;

	private NimbusCloudRenderer() {
	}

	/** Whether Nimbus should draw the clouds right now (setting on, no failure, no shader pack). */
	public static boolean enabled() {
		return NimbusConfig.get().enabled && !INSTANCE.failed && !IrisCompat.shaderPackInUse();
	}

	/**
	 * {@link #enabled()}, for the render thread: when Nimbus steps aside, its mesh and buffers
	 * (several MB) are freed instead of kept around.
	 */
	public static boolean active() {
		boolean enabled = enabled();
		if (!enabled && INSTANCE.holdsResources()) {
			INSTANCE.release();
		}

		return enabled;
	}

	private boolean holdsResources() {
		return this.ubo != null || this.meshBuffer != null || this.insideBuffer != null || this.mesh != null || this.pending != null;
	}

	private void release() {
		this.pending = null;
		this.builtRevision = -1;
		this.close();
	}

	public void prepare(
		final int color, final CloudStatus cloudStatus, final float bottomY, final int range, final Vec3 cameraPos, final long gameTime, final float partialTicks
	) {
		this.lastPrepareNanos = System.nanoTime();
		try {
			this.doPrepare(color, cloudStatus, bottomY, range, cameraPos, gameTime, partialTicks);
		} catch (RuntimeException e) {
			// Never take the game down because of clouds: fall back to vanilla for the session.
			LOGGER.error("Nimbus Clouds failed, falling back to vanilla clouds", e);
			this.failed = true;
			this.meshFaces = 0;
			this.insideFaces = 0;
		}
	}

	private void doPrepare(
		final int color, final CloudStatus cloudStatus, final float bottomY, final int range, final Vec3 cameraPos, final long gameTime, final float partialTicks
	) {
		Minecraft minecraft = Minecraft.getInstance();
		ClientLevel level = minecraft.level;
		if (level == null) {
			this.meshFaces = 0;
			this.insideFaces = 0;
			return;
		}

		NimbusConfig config = NimbusConfig.get();
		float rain = level.getRainLevel(partialTicks);
		float thunder = level.getThunderLevel(partialTicks);
		double seconds = (gameTime + (double) partialTicks) / 20.0;

		double windAngle = Math.toRadians(config.windDirection);
		double cloudSpaceX = cameraPos.x - Math.cos(windAngle) * config.windSpeed * seconds;
		double cloudSpaceZ = cameraPos.z - Math.sin(windAngle) * config.windSpeed * seconds;
		double cloudBottom = bottomY + config.heightOffset;

		LightState light = computeLight(minecraft, config, partialTicks, rain);
		CloudShape shape = this.desiredShape(level, config, rain, thunder, seconds, light);
		int radiusBlocks = Math.min(range * 16, config.maxDistance);
		if (cloudStatus == CloudStatus.FAST) {
			radiusBlocks /= 2;
		}

		int radius = Math.min(CloudMesher.MAX_RADIUS, Math.max(4, (int) Math.ceil((double) radiusBlocks / shape.cellWidth())));
		int camCellX = (int) Math.floor(cloudSpaceX / shape.cellWidth());
		int camCellZ = (int) Math.floor(cloudSpaceZ / shape.cellWidth());

		if (this.pending != null && this.pending.isDone()) {
			CompletableFuture<CloudMesher.Mesh> done = this.pending;
			this.pending = null;
			this.upload(done.join());
		}

		CloudMesher.Mesh current = this.mesh;
		boolean stale = current == null
			|| this.builtRevision != NimbusConfig.revision()
			|| !current.shape().equals(shape)
			|| current.radius() != radius
			|| Math.abs(camCellX - current.centerX()) * shape.cellWidth() > REBUILD_DRIFT_BLOCKS
			|| Math.abs(camCellZ - current.centerZ()) * shape.cellWidth() > REBUILD_DRIFT_BLOCKS;
		if (stale && this.pending == null) {
			int revision = NimbusConfig.revision();
			// Heights are copied here, on the render thread; the heavy terrain work happens on the worker.
			TerrainGrid terrainGrid = config.terrainInteraction
				? TerrainHeightCache.INSTANCE.snapshot(cameraPos.x, cameraPos.z, radius * (double) shape.cellWidth() + TerrainContext.PART_WIDTH, TERRAIN_FADE_IN_MILLIS)
				: TerrainGrid.EMPTY;
			// Where cloud space sat over the world when this mesh's wind step began.
			double windOffsetX = Math.cos(windAngle) * config.windSpeed * shape.windTime();
			double windOffsetZ = Math.sin(windAngle) * config.windSpeed * shape.windTime();
			this.pending = CompletableFuture.supplyAsync(() -> {
				long start = System.nanoTime();
				TerrainContext terrain = terrainGrid.isEmpty()
					? null
					: TerrainContext.create(terrainGrid, windOffsetX, windOffsetZ, cloudBottom, shape.thickness());
				CloudMesher.Mesh built = CloudMesher.build(shape, camCellX, camCellZ, radius, terrain);
				this.lastBuildMillis = (System.nanoTime() - start) / 1_000_000L;
				return built;
			}, this.worker);
			this.pendingRevision = revision;
		}

		if (current == null) {
			this.meshFaces = 0;
			this.insideFaces = 0;
			return;
		}

		// Everything below uses the uploaded mesh's own cell size, which may lag behind the settings.
		CloudShape meshShape = current.shape();
		int cellWidth = meshShape.cellWidth();
		int cellHeight = meshShape.cellHeight();

		// Local wind keeps moving each column in the shader until the next rebuild. Clouds near the
		// camera have moved by the wind at the camera, so look for the camera's cell in the unmoved mesh.
		float sinceBuild = (float) Math.max(0.0, seconds - meshShape.windTime());
		float flowX = 0.0F;
		float flowZ = 0.0F;
		if (current.flow() != null) {
			double[] sample = new double[5];
			current.flow().sample(cloudSpaceX / cellWidth - current.centerX(), cloudSpaceZ / cellWidth - current.centerZ(), sample);
			flowX = (float) (sample[2] * sinceBuild);
			flowZ = (float) (sample[3] * sinceBuild);
		}

		this.updateInsideFaces(
			current,
			(int) Math.floor((cloudSpaceX - flowX) / cellWidth) - current.centerX(),
			(int) Math.floor((cameraPos.y - cloudBottom) / cellHeight),
			(int) Math.floor((cloudSpaceZ - flowZ) / cellWidth) - current.centerZ()
		);

		// Inside a cloud, nearby voxels turn see-through over about half a second, so the player is never blind.
		long now = System.nanoTime();
		float step = Math.min(1.0F, (now - this.lastInsideNanos) / 1.0E9F / INSIDE_FADE_SECONDS);
		this.lastInsideNanos = now;
		this.insideAmount += ((this.cameraInsideCloud ? 1.0F : 0.0F) - this.insideAmount) * step;

		int quads = Math.max(this.meshFaces, this.insideFaces);
		if (quads == 0) {
			return;
		}

		this.lastPrepareInfo = "color=" + Integer.toHexString(color) + " bottomY=" + bottomY + " range=" + range + " camY=" + cameraPos.y;
		RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(6 * quads);
		this.writeUniforms(config, color, light, current, cloudSpaceX, cloudSpaceZ, (float) (cloudBottom - cameraPos.y), sinceBuild, flowX, flowZ);
	}

	private int pendingRevision = -1;
	private static final float INSIDE_FADE_SECONDS = 0.5F;
	private boolean cameraInsideCloud;
	private float insideAmount;
	private long lastInsideNanos = System.nanoTime();

	private CloudShape desiredShape(ClientLevel level, NimbusConfig config, float rain, float thunder, double seconds, LightState light) {
		long seed = ((BiomeManagerAccessor) level.getBiomeManager()).nimbusclouds$getBiomeZoomSeed();
		seed ^= level.dimension().identifier().hashCode() * 0x9E3779B97F4A7C15L;
		double coverage = Math.min(1.0, config.coverage + rain * 0.25 + thunder * 0.15);
		coverage = Math.round(coverage * 50.0) / 50.0;
		double stormThreshold = 1.01;
		if (config.storms) {
			double frequency = Math.min(1.0, config.stormFrequency + thunder * 0.4);
			if (frequency > 0.0) {
				stormThreshold = Math.round((1.0 - frequency * 0.42) * 50.0) / 50.0;
			}
		}

		double time = 0.0;
		if (config.evolutionSpeed > 0.0) {
			time = Math.floor(seconds / EVOLUTION_STEP_SECONDS) * EVOLUTION_STEP_SECONDS * config.evolutionSpeed / 600.0;
		}

		return new CloudShape(
			seed,
			config.cellWidth,
			config.cellHeight,
			CloudShape.layersFor(config.thickness, config.cellHeight),
			coverage,
			config.thickness,
			stormThreshold,
			time,
			light.meshX(),
			light.meshY(),
			light.meshZ(),
			// The wind pattern is sampled every step even when shapes do not evolve: it keeps moving.
			Math.floor(seconds / EVOLUTION_STEP_SECONDS) * EVOLUTION_STEP_SECONDS,
			config.windVariation,
			config.convergence
		);
	}

	private void upload(CloudMesher.Mesh built) {
		int bytes = built.byteLength();
		if (this.meshBuffer == null || this.meshBuffer.size() < bytes) {
			if (this.meshBuffer != null) {
				this.meshBuffer.close();
			}

			int capacity = Math.max(64 * 1024, (int) (bytes * 1.25));
			this.meshBuffer = new MappableRingBuffer(() -> "Nimbus cloud faces", USAGE_TEXEL, capacity);
		}

		if (bytes > 0) {
			this.meshBuffer.rotate();
			try (GpuBufferSlice.MappedView view = this.meshBuffer.currentBuffer().map(false, true)) {
				view.data().put(built.faces(), 0, bytes);
			}
		}

		this.mesh = built;
		this.meshFaces = built.faceCount();
		this.builtRevision = this.pendingRevision;
		this.insideMesh = null;
	}

	private void updateInsideFaces(CloudMesher.Mesh current, int camX, int camY, int camZ) {
		if (current == this.insideMesh && camX == this.insideX && camY == this.insideY && camZ == this.insideZ) {
			return;
		}

		this.insideMesh = current;
		this.insideX = camX;
		this.insideY = camY;
		this.insideZ = camZ;
		CloudMesher.FaceWriter faces = CloudMesher.insideFaces(current, camX, camY, camZ);
		this.cameraInsideCloud = faces.cameraInside;
		this.insideFaces = faces.count;
		if (faces.count == 0) {
			return;
		}

		if (this.insideBuffer == null) {
			this.insideBuffer = new MappableRingBuffer(() -> "Nimbus cloud inside faces", USAGE_TEXEL, INSIDE_BYTES);
		}

		this.insideBuffer.rotate();
		try (GpuBufferSlice.MappedView view = this.insideBuffer.currentBuffer().map(false, true)) {
			view.data().put(faces.data, 0, faces.count * CloudMesher.BYTES_PER_FACE);
		}
	}

	/**
	 * Light for this frame.
	 *
	 * @param dirX     direction towards the sun (or the moon at night), exact, for shading
	 * @param meshX    the same direction rounded to {@link #LIGHT_STEP_DEGREES}, baked into the mesh
	 * @param strength how strong direct light is, 0..1
	 * @param tint     hue of the sky, used for the shaded parts of the clouds
	 * @param sunset   sunrise/sunset colour (rgb) and amount (w)
	 */
	private record LightState(
		float dirX, float dirY, float dirZ, float meshX, float meshY, float meshZ, float strength, Vector3f tint, Vector4f sunset
	) {
	}

	private static LightState computeLight(Minecraft minecraft, NimbusConfig config, float partialTicks, float rain) {
		if (!config.sunLighting) {
			return new LightState(0.0F, 1.0F, 0.0F, 0.0F, 1.0F, 0.0F, 0.0F, new Vector3f(1.0F), new Vector4f(1.0F, 1.0F, 1.0F, 0.0F));
		}

		EnvironmentAttributeProbe probe = minecraft.gameRenderer.mainCamera().attributeProbe();
		double degrees = probe.getValue(EnvironmentAttributes.SUN_ANGLE, partialTicks);
		double sunAngle = Math.toRadians(degrees);
		// Same rotation the sky renderer applies to the sun: Y by -90 degrees, then X by the sun angle.
		float sunX = (float) -Math.sin(sunAngle);
		float sunY = (float) Math.cos(sunAngle);
		float clear = 1.0F - rain * 0.85F;
		boolean day = sunY > -0.15F;
		float strength = day ? smoothstep(-0.15F, 0.15F, sunY) * clear : 0.4F * smoothstep(0.15F, 0.4F, -sunY) * clear;
		float sign = day ? 1.0F : -1.0F;
		double quantised = Math.toRadians(Math.round(degrees / LIGHT_STEP_DEGREES) * LIGHT_STEP_DEGREES);
		// Self-shadowing uses a light at least a little above the horizon, or every face would be in shadow at dawn.
		float meshX = sign * (float) -Math.sin(quantised);
		float meshY = Math.max(0.12F, sign * (float) Math.cos(quantised));

		Vector3fc sky = probe.getValue(EnvironmentAttributes.SKY_COLOR, partialTicks);
		float max = Math.max(0.05F, Math.max(sky.x(), Math.max(sky.y(), sky.z())));
		// Only the hue of the sky: brightness already comes from vanilla's cloud colour.
		Vector3f tint = new Vector3f(sky.x() / max, sky.y() / max, sky.z() / max).lerp(new Vector3f(1.0F), 0.2F + 0.5F * rain);
		Vector4fc sunset = probe.getValue(EnvironmentAttributes.SUNRISE_SUNSET_COLOR, partialTicks);
		return new LightState(
			sign * sunX, sign * sunY, 0.0F, meshX, meshY, 0.0F, strength, tint, new Vector4f(sunset.x(), sunset.y(), sunset.z(), sunset.w() * clear)
		);
	}

	private void writeUniforms(
		NimbusConfig config, int color, LightState light, CloudMesher.Mesh current, double cloudSpaceX, double cloudSpaceZ, float relativeBottom,
		float sinceBuild, float flowX, float flowZ
	) {
		CloudShape shape = current.shape();
		Vector4f cloudColor = ARGB.vector4fFromARGB32(color);
		if (this.ubo == null) {
			this.ubo = new MappableRingBuffer(() -> "Nimbus cloud UBO", USAGE_UBO, UBO_SIZE);
		}

		try (GpuBufferSlice.MappedView view = this.ubo.currentBuffer().map(false, true)) {
			Std140Builder.intoBuffer(view.data())
				.putVec4(cloudColor)
				.putVec4(
					(float) (current.centerX() * (double) shape.cellWidth() - cloudSpaceX),
					relativeBottom,
					(float) (current.centerZ() * (double) shape.cellWidth() - cloudSpaceZ),
					(float) config.opacity
				)
				.putVec4(shape.cellWidth(), shape.cellHeight(), shape.cellWidth(), shape.layers())
				.putVec4(light.dirX(), light.dirY(), light.dirZ(), light.strength())
				.putVec4(light.sunset())
				.putVec4(light.tint().x(), light.tint().y(), light.tint().z(), (float) current.radius() * shape.cellWidth())
				.putIVec4(
					current.flow() == null ? 0 : current.flow().origin(),
					FlowGrid.SPACING,
					current.flow() == null ? 0 : current.flow().side(),
					current.flowOffset()
				)
				.putVec4(sinceBuild, flowX, flowZ, this.insideAmount);
		}
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0F, Math.min(1.0F, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0F - 2.0F * t);
	}

	private boolean hasSomethingToDraw() {
		return this.ubo != null && (this.meshFaces > 0 || this.insideFaces > 0) && !this.failed;
	}

	public void render(final RenderPass renderPass) {
		if (this.hasSomethingToDraw()) {
			renderPass.pushDebugGroup(() -> "Nimbus Clouds");
			RenderSystem.bindDefaultUniforms(renderPass);
			this.draw(renderPass, NimbusPipelines.CLOUDS);
			renderPass.popDebugGroup();
		}
	}

	public void renderOit(final OitStage stage, final GpuTextureView mainDepthTextureView, final OitRenderPassProvider.Parameters params) {
		if (!this.hasSomethingToDraw()) {
			return;
		}

		GpuSampler nearestSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
		RenderPipeline pipeline = NimbusPipelines.OIT_CLOUDS.getPipeline(stage);
		try (RenderPass renderPass = OitRenderPassProvider.createRenderPass(stage, () -> "Nimbus Clouds", params)) {
			if (stage == OitStage.DEPTH_BOUNDS) {
				renderPass.setPipeline(RenderSystem.getCompiledPipeline(RenderPipelines.BLIT_DEPTH_DURING_DEPTH_BOUNDS));
				renderPass.setUniform("InSampler", mainDepthTextureView, nearestSampler);
				renderPass.draw(3, 1, 0, 0);
			}

			this.draw(renderPass, pipeline);
		}
	}

	private void draw(RenderPass renderPass, RenderPipeline pipeline) {
		GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy());
		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		renderPass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
		renderPass.setUniform("DynamicTransforms", dynamicTransforms);
		renderPass.setIndexBuffer(indices.getBuffer(), indices.type());
		renderPass.setVertexBuffer(0, null);
		renderPass.setUniform("CloudInfo", this.ubo.currentBuffer());
		if (this.meshFaces > 0 && this.meshBuffer != null) {
			renderPass.setUniform("CloudFaces", this.meshBuffer.currentBuffer());
			renderPass.drawIndexed(6 * this.meshFaces, 1, 0, 0, 0);
		}

		if (this.insideFaces > 0 && this.insideBuffer != null) {
			renderPass.setUniform("CloudFaces", this.insideBuffer.currentBuffer());
			renderPass.drawIndexed(6 * this.insideFaces, 1, 0, 0, 0);
		}
	}

	/** One-line summary for debugging and the automated test. */
	public String debugState() {
		CloudMesher.Mesh m = this.mesh;
		return "faces=" + this.meshFaces + " inside=" + this.insideFaces + " inCloud=" + this.cameraInsideCloud + String.format(java.util.Locale.ROOT, "/%.2f", this.insideAmount) + " pending=" + (this.pending != null) + " failed=" + this.failed
			+ (m == null ? " mesh=none" : " center=" + m.centerX() + "," + m.centerZ() + " radius=" + m.radius() + " shape=" + m.shape())
			+ (m != null && m.flow() != null ? " " + m.flow().stats() : "")
			+ (m != null && m.terrain() != null ? " terrain=" + m.terrain().describe() : " terrain=none")
			+ " buildMs=" + this.lastBuildMillis + " lastPrepare=" + this.lastPrepareInfo;
	}

	/**
	 * Debugging aid: writes a top-down map of the current mesh's clouds over a square of the world.
	 * Brightness is cloud top height, yellow means the base was lifted, red marks ground that reaches the clouds.
	 */
	public void writeTopMap(java.nio.file.Path file, int worldX0, int worldZ0, int sizeBlocks) throws java.io.IOException {
		CloudMesher.Mesh m = this.mesh;
		if (m == null) {
			return;
		}

		CloudShape shape = m.shape();
		NimbusConfig config = NimbusConfig.get();
		double angle = Math.toRadians(config.windDirection);
		double offX = Math.cos(angle) * config.windSpeed * shape.windTime();
		double offZ = Math.sin(angle) * config.windSpeed * shape.windTime();
		int w = shape.cellWidth();
		int cells = sizeBlocks / w;
		int scale = 4;
		java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(cells * scale, cells * scale, java.awt.image.BufferedImage.TYPE_INT_RGB);
		dev.nimbusclouds.client.cloud.CloudField field = new dev.nimbusclouds.client.cloud.CloudField(shape);
		double[] scratch = new double[dev.nimbusclouds.client.cloud.CloudField.SCRATCH];
		byte[] storm = new byte[1];
		for (int j = 0; j < cells; j++) {
			for (int i = 0; i < cells; i++) {
				double worldX = worldX0 + (i + 0.5) * w;
				double worldZ = worldZ0 + (j + 0.5) * w;
				int cellX = (int) Math.floor((worldX - offX) / w);
				int cellZ = (int) Math.floor((worldZ - offZ) / w);
				long mask = field.column(cellX, cellZ, storm, 0, m.flow(), m.centerX(), m.centerZ(), m.terrain(), scratch);
				int rgb;
				if (mask == 0L) {
					rgb = 0x6688CC;
				} else {
					int top = 63 - Long.numberOfLeadingZeros(mask);
					int bottom = Long.numberOfTrailingZeros(mask);
					int v = 90 + 165 * top / shape.layers();
					rgb = bottom > 0 ? (v << 16 | v << 8 | v / 3) : (v << 16 | v << 8 | v);
				}

				if (m.terrain() != null && m.terrain().grid().carveHeight(worldX, worldZ) > m.terrain().baseY() - 6.0) {
					rgb = (rgb >> 1 & 0x7F7F7F) + 0x800000;
				}

				for (int dy = 0; dy < scale; dy++) {
					for (int dx = 0; dx < scale; dx++) {
						image.setRGB(i * scale + dx, j * scale + dy, rgb);
					}
				}
			}
		}

		javax.imageio.ImageIO.write(image, "png", file.toFile());
	}

	private String lastPrepareInfo = "never";
	private volatile long lastBuildMillis = -1L;

	public void endFrame() {
		if (this.ubo != null) {
			this.ubo.rotate();
		}

		// Clouds switched off (by the player or another mod): vanilla stops calling prepare, so free the mesh.
		if (System.nanoTime() - this.lastPrepareNanos > IDLE_RELEASE_NANOS && this.holdsResources()) {
			this.release();
		}
	}

	private static final long IDLE_RELEASE_NANOS = 5_000_000_000L;
	private long lastPrepareNanos = System.nanoTime();

	/** Called by vanilla when resources reload: build a fresh mesh, keep drawing the old one meanwhile. */
	public void markForRebuild() {
		this.builtRevision = -1;
	}

	@Override
	public void close() {
		if (this.ubo != null) {
			this.ubo.close();
			this.ubo = null;
		}

		if (this.meshBuffer != null) {
			this.meshBuffer.close();
			this.meshBuffer = null;
		}

		if (this.insideBuffer != null) {
			this.insideBuffer.close();
			this.insideBuffer = null;
		}

		this.mesh = null;
		this.insideMesh = null;
		this.meshFaces = 0;
		this.insideFaces = 0;
	}
}
