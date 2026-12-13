package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.nimbusclouds.client.cloud.CloudField;
import dev.nimbusclouds.client.cloud.CloudKind;
import dev.nimbusclouds.client.cloud.CloudMesher;
import dev.nimbusclouds.client.cloud.CloudShape;
import dev.nimbusclouds.client.cloud.FlowGrid;
import dev.nimbusclouds.client.cloud.RainShafts;
import dev.nimbusclouds.client.compat.DistantHorizonsCompat;
import dev.nimbusclouds.client.compat.FarViewCompat;
import dev.nimbusclouds.client.compat.IrisCompat;
import dev.nimbusclouds.client.compat.VoxyCompat;
import dev.nimbusclouds.client.config.NimbusConfig;
import dev.nimbusclouds.client.mixin.BiomeManagerAccessor;
import dev.nimbusclouds.client.climate.Aridity;
import dev.nimbusclouds.client.climate.AridityGrid;
import dev.nimbusclouds.client.climate.AridityMap;
import dev.nimbusclouds.client.terrain.TerrainContext;
import dev.nimbusclouds.client.terrain.TerrainGrid;
import dev.nimbusclouds.client.terrain.GroundMap;
import dev.nimbusclouds.client.weather.Lightning;
import dev.nimbusclouds.client.weather.WeatherTransition;
import dev.nimbusclouds.client.terrain.TerrainHeightCache;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitRenderPassProvider;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Draws the volumetric clouds in place of vanilla's {@code CloudRenderer}.
 *
 * <p>Each {@link CloudKind} is a {@link Layer}: its own mesh, built on a background thread around
 * the camera in "cloud space" (world space minus that level's wind drift), at its own height.
 * Every frame only small uniform buffers are written with the camera offset, so clouds glide
 * smoothly; a mesh is rebuilt when the camera drifts far from its centre, when the weather or
 * settings change, or when cloud shapes evolve.
 */
public final class NimbusCloudRenderer implements AutoCloseable {
	/**
	 * The thin upper levels with a distant ring of voxels twice as wide past {@link #UPPER_NEAR_FACTOR}
	 * times the low clouds' reach: further out their voxels were less than two pixels wide, millions of
	 * faces for detail nobody sees. (Before INSTANCE: its constructor reads it.)
	 */
	private static final List<CloudKind> UPPER_RINGS = List.of(CloudKind.ALTOCUMULUS, CloudKind.CIRRUS);
	private static final int UPPER_NEAR_FACTOR = 2;

	public static final NimbusCloudRenderer INSTANCE = new NimbusCloudRenderer();

	private static final Logger LOGGER = LogUtils.getLogger();
	private static final int UBO_SIZE = (13 + Lightning.MAX_FLASHES) * 16;
	/** How much the heaviest rain dims what is behind it, per block: about 150 blocks of visibility. */
	private static final float RAIN_EXTINCTION = 0.007F;
	/** What a build of one level produced. */
	private record Built(CloudMesher.Mesh mesh, RainShafts.Faces rain) {
	}
	private static final int USAGE_UBO = 2 | 128;
	private static final int USAGE_TEXEL = 2 | 256;
	private static final double REBUILD_DRIFT_BLOCKS = 48.0;
	/** The sun's direction is baked into the mesh (self-shadowing); rebuild when it moves this much. */
	private static final double LIGHT_STEP_DEGREES = 2.0;
	private static final double EVOLUTION_STEP_SECONDS = FlowGrid.STEP_SECONDS;
	/** Testing aid: false makes each shape step pop in at once, as before the morph. */
	public static boolean shapeMorph = true;
	/**
	 * Newly loaded terrain eases its effect on the cloud shapes in over this long, so they do not pop.
	 * The shaders cut the clouds at the real terrain meanwhile (see {@link TerrainCut}).
	 */
	private static final long TERRAIN_FADE_IN_MILLIS = 4_000L;
	/** Giant storms are much wider than the loaded world: their terrain snapshot stops here, in blocks. */
	private static final double GIANT_TERRAIN_BLOCKS = 1024.0;
	private static final int INSIDE_BYTES = 6 * 27 * CloudMesher.BYTES_PER_FACE;
	private static final float INSIDE_FADE_SECONDS = 0.5F;
	private static final long IDLE_RELEASE_NANOS = 5_000_000_000L;
	/** Where the sun-shade rays start around the camera, in blocks: a soft edge instead of a hard one. */
	private static final int[][] SHADE_SAMPLES = {{0, 0}, {10, 0}, {-10, 0}, {0, 10}, {0, -10}, {7, 7}, {-7, -7}, {7, -7}, {-7, 7}};
	/** Light under a thick cloud, as a fraction of the open-sky light. */
	private static final float SHADE_DEPTH = 0.45F;
	/**
	 * The same with the shadows on the ground: they already darken the ground, the buildings and the mobs
	 * where the clouds are; the sky light only dims a little more for the rest (the hand, water, particles).
	 */
	private static final float SHADE_DEPTH_WITH_SHADOWS = 0.15F;
	private static final float SHADE_SECONDS = 1.2F;
	/**
	 * The sky slopes down with distance like a shallow cone (a round planet's curve looks too round in
	 * a world of blocks), so the farthest clouds sink to the horizon and touch the land there. The
	 * slope is set so that the base of the low clouds reaches this far below sea level at 70% of
	 * their reach, before they fade out (wherever the camera is)...
	 */
	private static final double HORIZON_SINK = 40.0;
	/**
	 * With land drawn out to the horizon (Distant Horizons, Voxy, Sprez's Far View) the clouds stay
	 * level over it, as over a real planet, where the deck only sinks a few blocks in 10 km: sinking
	 * them would sink them behind and into the distant mountains. They sink as much as a planet of
	 * this radius would make them (in blocks, the real Earth's), and vanish into the haze.
	 */
	private static final double PLANET_RADIUS = 6.4E6;
	/** ...but never steeper than this, in blocks down per block out. */
	private static final double MAX_SKY_SLOPE = 0.15;
	/** Around the camera the clouds stay level out to this share of the horizon distance... */
	private static final double SKY_FLAT = 0.3;
	/** How much of the gaps an overcast sky closes: the low clouds' coverage at full overcast. */
	private static final double OVERCAST_COVERAGE = 0.96;
	/** How much an overcast sky dims the sunlight on the clouds, as a share of what rain does. */
	private static final float OVERCAST_DIMMING = 0.7F;
	/** ...then bend over this many times that flat radius into the straight slope (see {@link #skyDrop}). */
	private static final double SKY_KNEE = 0.65;
	/** Distant clouds never reach further than this, in blocks. */
	private static final int MAX_FAR_BLOCKS = 16384;
	/**
	 * The distant low clouds are rings around the detailed mesh, each twice as far out as the one
	 * before, with voxels twice as wide: they look about as fine as the detailed ones at its edge.
	 */
	private static final int FAR_RINGS = 6;
	/** A ring's cells grow so its radius stays within this many (the last ring stretches to the full distance). */
	private static final int FAR_MAX_CELLS = 384;
	/** The widest spacing of the rain curtains of the distant rings, in blocks. */
	private static final int FAR_RAIN_SLICES_MAX = 256;

	private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "Nimbus Clouds mesher");
		thread.setDaemon(true);
		thread.setPriority(Thread.NORM_PRIORITY - 1);
		return thread;
	});
	/** One layer per cloud level (indexed by {@link CloudKind#ordinal()}), then the rings of distant low clouds. */
	private final Layer[] layers = Stream.concat(
		Arrays.stream(CloudKind.values()).map(kind -> new Layer(kind, -1)),
		Stream.concat(
			java.util.stream.IntStream.range(0, FAR_RINGS).mapToObj(ring -> new Layer(CloudKind.CUMULUS, ring)),
			UPPER_RINGS.stream().map(kind -> new Layer(kind, 0))
		)
	).toArray(Layer[]::new);
	/** Layers sorted farthest first, so translucent levels blend in the right order. */
	private final Layer[] drawOrder = this.layers.clone();
	/** Debugging aid: measure GPU time per level (set by the performance test). */
	public static volatile boolean profiling;
	private final GpuTimer gpuTimer = new GpuTimer("cumulus", "altocumulus", "cirrus", "stratospheric", "cumulonimbus", "cumulus_far", "fading", "rain");
	private double prepareNanos;
	/**
	 * The view's left, right, bottom and top planes (a, b, c, d each, normalised, camera-relative), or
	 * null when nothing should be culled by view (panoramic screenshots).
	 */
	private float @Nullable [] viewPlanes;
	/** World height of the base of the low clouds at the last prepare, or NaN. */
	private double deckBottomY = Double.NaN;
	private boolean failed;
	/** Distance to the farthest cloud vertex, in blocks (for the camera's far plane). */
	private volatile float reach;
	/** Vanilla asked for the clouds this frame (with a shader pack, it may not). */
	private boolean preparedThisFrame;
	/** Eased sky-light multiplier under the clouds, 1 in the open. */
	private volatile float skyShade = 1.0F;
	/** Eased share of the sun (or moon) seen through the nearer clouds, 1 in the open. */
	private float sunThrough = 1.0F;
	private long lastShadeNanos = System.nanoTime();
	private String lastPrepareInfo = "never";
	/** Terrain heights for the shaders: no cloud or rain below them. */
	private final TerrainCut terrainCut = new TerrainCut();
	/** Shadows of the low clouds and the giant storms on the ground. */
	private final CloudShadows shadows = new CloudShadows();
	/** The shader pack's sky, for the clouds drawn over a pack. */
	private final SkyProbe skyProbe = new SkyProbe();
	private boolean skyProbeFailed;
	/** How far a cloud sinks per square block of horizontal distance: 1 / (2 × planet radius). */
	/** Slope of the sky cone, blocks down per block out. */
	private float skySlope;
	/** Radius of the level disc around the camera, in blocks. */
	private float skyFlat;
	/** How far below eye level the far edge of the clouds is, blocks down per block out (0 from below them). */
	private volatile float skyDip;
	/** The shaders' TerrainCut vector for this frame. */
	private float[] terrainUniform = new float[4];
	private long lastPrepareNanos = System.nanoTime();

	private NimbusCloudRenderer() {
	}

	/**
	 * Whether Nimbus handles the clouds right now: setting on, no failure, and either no shader pack
	 * or the "clouds with shader packs" setting on.
	 */
	public static boolean enabled() {
		NimbusConfig config = NimbusConfig.get();
		return config.enabled && !INSTANCE.failed && (config.shaderPackClouds || !IrisCompat.shaderPackInUse());
	}

	/**
	 * How far the sky's horizon should sink below eye level to meet the far edge of the clouds, as
	 * blocks down per block out; 0 when Nimbus is off or the camera is below the clouds.
	 */
	public static float skyDip() {
		return enabled() ? INSTANCE.skyDip : 0.0F;
	}

	/** How far the clouds reach from the camera, in blocks; 0 when Nimbus is off. */
	public static float cloudReach() {
		return enabled() ? INSTANCE.reach : 0.0F;
	}

	/** A shader pack is active: Nimbus draws after the pack instead of inside the world passes. */
	public static boolean overShaderPack() {
		return IrisCompat.shaderPackInUse();
	}

	/**
	 * Draws the clouds over a shader pack's finished frame, depth-tested against the world. Packs that
	 * switch clouds off stop vanilla from preparing them, so they are prepared here when needed.
	 */
	public static void renderOverShaderPack(LevelRenderState state, RenderTarget target) {
		NimbusCloudRenderer self = INSTANCE;
		boolean prepared = self.preparedThisFrame;
		self.preparedThisFrame = false;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null || !overShaderPack() || !active()) {
			return;
		}

		// The player's own cloud setting (Iris reports OFF for packs that draw their own clouds).
		CloudStatus status = minecraft.options.cloudStatus().get();
		if (status == CloudStatus.OFF || ARGB.alpha(state.cloudColor) == 0) {
			return;
		}

		if (!prepared) {
			self.prepare(
				state.cloudColor, status, state.cloudHeight, minecraft.options.cloudRange().get(), state.cameraRenderState.pos, state.gameTime,
				state.worldPartialTicks
			);
			// That was this frame's own preparation, not the game's for the next one: left set, it made
			// every other frame skip preparing (shadows drawn one frame in two, clouds updated at half rate).
			self.preparedThisFrame = false;
		}

		boolean clouds = self.hasSomethingToDraw();
		// Voxy's terrain into the depth first: with a pack it keeps that depth to itself, and the clouds,
		// their shadows and the fog would take its terrain for open sky.
		LodDepthMerge.INSTANCE.merge(target);
		// The shadows on the pack's finished ground (the sky, where nothing was drawn, is left alone).
		try {
			self.shadows.renderOverPack(target, state.cameraRenderState.viewRotationMatrix, self.terrainCut.buffer());
		} catch (RuntimeException e) {
			LOGGER.error("Nimbus Clouds failed to draw the cloud shadows over the shader pack", e);
			self.shadows.release();
		}

		// The pack's sky, read before the clouds cover it. Without it the clouds keep the game's colours.
		GpuTextureView sky = null;
		if (clouds && !self.skyProbeFailed) {
			try {
				sky = self.skyProbe.update(target);
			} catch (RuntimeException e) {
				LOGGER.error("Nimbus Clouds could not read the shader pack's sky; the clouds keep the game's colours", e);
				self.skyProbeFailed = true;
				self.skyProbe.close();
			}
		}

		// The level renderer has already taken the camera's rotation off the model-view stack by now:
		// without it the clouds would turn with the view, stuck to the screen like the hand.
		Matrix4fStack modelViewStack = RenderSystem.getModelViewStack();
		modelViewStack.pushMatrix();
		modelViewStack.mul(state.cameraRenderState.viewRotationMatrix);
		try {
			if (clouds) {
				try (RenderPass renderPass = RenderSystem.getDevice()
						.createCommandEncoder()
						.createRenderPass(() -> "Nimbus Clouds over shader pack", target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
					renderPass.pushDebugGroup(() -> "Nimbus Clouds");
					RenderSystem.bindDefaultUniforms(renderPass);
					if (sky != null) {
						self.draw(renderPass, NimbusPipelines.PACK_CLOUDS, NimbusPipelines.PACK_FADING_CLOUDS, NimbusPipelines.PACK_RAIN_SHAFTS, sky);
					} else {
						self.draw(renderPass, NimbusPipelines.CLOUDS, NimbusPipelines.FADING_CLOUDS, NimbusPipelines.RAIN_SHAFTS, null);
					}

					renderPass.popDebugGroup();
				}
			}

			// The ground fog goes over everything, the clouds included, as without a pack.
			VolumetricFog.INSTANCE.renderOverShaderPack();
		} finally {
			modelViewStack.popMatrix();
		}
	}

	/**
	 * {@link #enabled()}, for the render thread: when Nimbus steps aside, its meshes and buffers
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
		for (Layer layer : this.layers) {
			if (layer.holdsResources()) {
				return true;
			}
		}

		return false;
	}

	private void release() {
		for (Layer layer : this.layers) {
			layer.release();
		}

		this.terrainCut.close();
		this.shadows.release();
		this.skyProbe.close();
	}

	public void prepare(
		final int color, final CloudStatus cloudStatus, final float bottomY, final int range, final Vec3 cameraPos, final long gameTime, final float partialTicks
	) {
		this.lastPrepareNanos = System.nanoTime();
		this.preparedThisFrame = true;
		try {
			this.doPrepare(color, cloudStatus, bottomY, range, cameraPos, gameTime, partialTicks);
			this.prepareNanos += (System.nanoTime() - this.lastPrepareNanos - this.prepareNanos) * 0.05;
		} catch (RuntimeException e) {
			// Never take the game down because of clouds: fall back to vanilla for the session.
			LOGGER.error("Nimbus Clouds failed, falling back to vanilla clouds", e);
			this.failed = true;
			for (Layer layer : this.layers) {
				layer.meshFaces = 0;
				layer.insideFaces = 0;
			}
		}
	}

	private void doPrepare(
		final int color, final CloudStatus cloudStatus, final float bottomY, final int range, final Vec3 cameraPos, final long gameTime, final float partialTicks
	) {
		Minecraft minecraft = Minecraft.getInstance();
		ClientLevel level = minecraft.level;
		if (level == null) {
			for (Layer layer : this.layers) {
				layer.meshFaces = 0;
				layer.insideFaces = 0;
			}

			return;
		}

		NimbusConfig config = NimbusConfig.get();
		// The clouds run ahead of the rain and behind it (see WeatherTransition), and overcast spells cover the sky.
		float rain = WeatherTransition.cloudRain(partialTicks);
		float thunder = WeatherTransition.cloudThunder(partialTicks);
		float overcast = WeatherTransition.overcast(partialTicks);
		float calm = WeatherTransition.calm(partialTicks);
		double seconds = (gameTime + (double) partialTicks) / 20.0;
		double cloudBottom = Math.max(bottomY + config.heightOffset, config.minHeight > 0 ? config.minHeight : Double.NEGATIVE_INFINITY);
		this.deckBottomY = cloudBottom;
		LightState light = computeLight(minecraft, config.sunLighting, partialTicks, Math.max(rain, OVERCAST_DIMMING * overcast));
		// The shadows need the terrain heights too (to leave caves alone), even when the clouds ignore the terrain.
		boolean shadowsOn = config.cloudShadows;
		this.terrainCut.update(config.terrainInteraction || shadowsOn, cameraPos);
		this.terrainUniform = config.terrainInteraction ? this.terrainCut.uniform(cameraPos) : new float[4];
		int radiusBlocks = Math.min(range * 16, config.maxDistance);
		if (cloudStatus == CloudStatus.FAST) {
			radiusBlocks /= 2;
		}

		// Distant clouds reach as far as Distant Horizons', Voxy's or Far View's terrain, or the configured distance.
		int distant = Math.max(Math.max(DistantHorizonsCompat.renderDistanceBlocks(), VoxyCompat.renderDistanceBlocks()), FarViewCompat.renderDistanceBlocks());
		int farBlocks = config.farDistance <= 0 ? 0 : Math.min(MAX_FAR_BLOCKS, distant > 0 ? distant : config.farDistance);

		boolean farActive = farBlocks >= radiusBlocks * 1.25;
		// The land is looked up for dry biomes, and for where the rain seen from afar falls as snow.
		AridityMap.INSTANCE.request(config.dryBiomes > 0.0 || config.distantRain ? Math.max(radiusBlocks, farBlocks) : 0);
		// Clouds keep clear of the ground out to their farthest reach, also where nothing is loaded.
		GroundMap.INSTANCE.request(config.terrainInteraction ? Math.max(radiusBlocks, farActive ? farBlocks : 0) : 0);
		// The low clouds' reach decides how round the sky is: their far edge sinks into the horizon,
		// unless the land itself goes on to the horizon (then they stay level over it).
		double horizon = 0.7 * (farActive ? farBlocks : radiusBlocks);
		boolean landToHorizon = farActive && distant > 0 && !GroundMap.disabledForTests;
		double sink = landToHorizon
			? horizon * horizon / (2.0 * PLANET_RADIUS)
			: Math.max(0.0, cloudBottom - level.getSeaLevel()) + HORIZON_SINK;
		this.skyFlat = (float) (SKY_FLAT * horizon);
		this.skySlope = (float) Math.min(MAX_SKY_SLOPE, sink / Math.max(1.0, ramp(horizon - this.skyFlat, this.skyFlat * SKY_KNEE)));
		// Seen from above, the middle of the deck at the horizon distance is where the sky should meet the clouds.
		double edge = cloudBottom + 0.5 * config.thickness - this.skyDrop(horizon);
		this.skyDip = (float) Math.max(0.0, Math.min(0.35, (cameraPos.y - edge) / horizon));

		this.viewPlanes = viewPlanes(minecraft);

		long seed = ((BiomeManagerAccessor) level.getBiomeManager()).nimbusclouds$getBiomeZoomSeed();
		seed ^= level.dimension().identifier().hashCode() * 0x9E3779B97F4A7C15L;
		int quads = 0;
		// The rings in use: each ends twice as far out as it starts, the last at the full distance
		// (it takes in a short remainder rather than leave a thin ring after it).
		int rings = 0;
		if (farActive) {
			rings = 1;
			while (rings < FAR_RINGS && (long) radiusBlocks << rings < farBlocks * 0.8) {
				rings++;
			}
		}

		for (Layer layer : this.layers) {
			CloudShape shape = desiredShape(layer.kind, seed, config, rain, thunder, overcast, calm, seconds, light);
			int layerRadius = radiusBlocks;
			int nearBlocks = radiusBlocks;
			// The reach of the mesh, when shorter than the level's (the haze still goes by the level's).
			int meshBlocks = -1;
			layer.vanillaRange = range * 16.0F;
			layer.fadesOut = true;
			if (layer.kind != CloudKind.CUMULUS) {
				// The upper levels (and the giant storms) are cheap (one to three voxels thick): they go all the way out, the
				// detailed mesh close by and, for some, a ring of coarser voxels further out.
				layerRadius = Math.max(radiusBlocks, farBlocks);
				int nearReach = radiusBlocks * UPPER_NEAR_FACTOR;
				// As far as the detailed mesh alone used to go, so the far edge stays where it was.
				double reach = shape == null ? 0.0 : Math.min(layerRadius * layer.kind.radiusFactor, CloudMesher.MAX_RADIUS * (double) shape.cellWidth());
				boolean ringed = shape != null && UPPER_RINGS.contains(layer.kind) && reach > nearReach * layer.kind.radiusFactor * 1.25;
				if (layer.far) {
					if (!ringed) {
						shape = null;
					} else {
						CloudShape s0 = shape;
						shape = new CloudShape(
							s0.seed(), s0.cellWidth() * 2, s0.cellHeight(), s0.layers(), s0.coverage(), s0.thickness(), s0.stormThreshold(), s0.time(),
							s0.lightX(), s0.lightY(), s0.lightZ(), s0.windTime(), s0.windVariation(), s0.convergence(), s0.kind(), s0.windAngle(), s0.giantStorms()
						);
						// The detailed mesh's actual reach in blocks (prepare counts the hole in this ring's cells).
						int nearCells = (int) Math.ceil(nearReach * layer.kind.radiusFactor / (shape.cellWidth() / 2));
						nearBlocks = nearCells * (shape.cellWidth() / 2);
						meshBlocks = (int) Math.floor(reach / layer.kind.radiusFactor);
					}
				} else if (ringed) {
					meshBlocks = nearReach;
					layer.fadesOut = false;
				}
			} else if (shape != null && layer.far) {
				if (layer.ring >= rings) {
					shape = null;
				} else {
					boolean last = layer.ring == rings - 1;
					nearBlocks = radiusBlocks << layer.ring;
					layerRadius = last ? farBlocks : radiusBlocks << layer.ring + 1;
					// Voxels twice as wide in each ring, and half as tall as wide past the first: stacks of
					// thin voxels would only add side faces too small to see from that far.
					int cell = Math.max(config.cellWidth << layer.ring + 1, (layerRadius + FAR_MAX_CELLS - 1) / FAR_MAX_CELLS);
					cell = (cell + config.cellWidth - 1) / config.cellWidth * config.cellWidth;
					shape = coarser(shape, cell, config.cellHeight * Math.max(1, cell / (config.cellWidth * 2)));
					layer.fadesOut = last;
				}
			} else if (layer.kind == CloudKind.CUMULUS) {
				layer.fadesOut = !farActive;
			}

			layer.hazeBlocks = layer.kind == CloudKind.CUMULUS ? (farActive ? farBlocks : radiusBlocks) : (float) (layerRadius * layer.kind.radiusFactor);

			if (shape == null) {
				layer.release();
				continue;
			}

			layer.prepare(
				config, shape, color, light, cloudBottom + layer.kind.altitude, meshBlocks >= 0 ? meshBlocks : layerRadius, nearBlocks, cameraPos, seconds
			);
			quads = Math.max(quads, Math.max(layer.meshFaces, layer.insideFaces));
		}

		if (quads > 0) {
			this.lastPrepareInfo = "color=" + Integer.toHexString(color) + " bottomY=" + bottomY + " range=" + range + " camY=" + cameraPos.y;
			RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(6 * quads);
		}

		this.updateSkyShade(config, light, cameraPos, rain, shadowsOn);
		// Lightning shows by how much it outshines the daylight: the clouds' own brightness stands for it.
		Vector4f daylightColor = ARGB.vector4fFromARGB32(color);
		float daylight = 0.3F * daylightColor.x() + 0.59F * daylightColor.y() + 0.11F * daylightColor.z();
		this.flashUniform = Lightning.uniform(cameraPos, partialTicks, daylight, this::skyDrop);
		this.prepareShadows(
			shadowsOn, config, config.sunLighting ? light : computeLight(minecraft, true, partialTicks, Math.max(rain, OVERCAST_DIMMING * overcast)), cameraPos,
			cloudBottom, seconds
		);

		float farthest = 0.0F;
		for (Layer layer : this.layers) {
			CloudMesher.Mesh m = layer.mesh;
			if (m != null && layer.meshFaces > 0) {
				// Mesh radius plus the drift before the next rebuild, and the height above the camera.
				double horizontal = (m.radius() + 2.0) * m.shape().cellWidth() + REBUILD_DRIFT_BLOCKS * 2.0;
				double vertical = Math.abs(cloudBottom + layer.kind.altitude - cameraPos.y) + m.shape().layers() * m.shape().cellHeight()
					+ this.skyDrop(horizontal);
				farthest = Math.max(farthest, (float) Math.hypot(horizontal, vertical));
			}
		}

		this.reach = farthest;

		double camY = cameraPos.y;
		Arrays.sort(this.drawOrder, Comparator.comparingDouble(
			(Layer layer) -> -Math.abs(camY - (cloudBottom + layer.kind.altitude + 40.0)) - (layer.far ? 0.5 + 0.1 * layer.ring : 0.0)
		));
	}

	/**
	 * Visual only: how much of the sky light reaches the camera through the clouds between it and
	 * the sun (or moon). The lightmap multiplies its sky factor by this; game light levels are untouched.
	 */
	public static float skyLightFactor() {
		return enabled() ? INSTANCE.skyShade : 1.0F;
	}

	/**
	 * How hard it rains under the low clouds at a world column, 0..1: storm cells pour, the tallest
	 * towers give showers, everything else is dry. 0 when Nimbus is off or has no clouds yet.
	 */
	public static float cloudRainAt(double worldX, double worldZ) {
		if (!enabled()) {
			return 0.0F;
		}

		// Under a giant cumulonimbus it pours (until its tower has rained out, leaving the anvil aloft).
		Layer giant = INSTANCE.layers[CloudKind.CUMULONIMBUS.ordinal()];
		CloudMesher.Mesh gm = giant.mesh;
		int[] gcell = giant.cellAt(worldX, worldZ);
		if (gm != null && gcell != null && (gm.column(gcell[0], gcell[1]) & 3L) != 0L) {
			return 1.0F;
		}

		Layer low = INSTANCE.layers[CloudKind.CUMULUS.ordinal()];
		CloudMesher.Mesh m = low.mesh;
		int[] cell = low.cellAt(worldX, worldZ);
		if (m == null || cell == null) {
			return 0.0F;
		}

		long column = m.column(cell[0], cell[1]);
		if (column == 0L) {
			return 0.0F;
		}

		int storm = m.storm(cell[0], cell[1]);
		if (storm > 0) {
			return Math.min(1.0F, 0.4F + 0.3F * storm);
		}

		double top = (64 - Long.numberOfLeadingZeros(column)) * m.shape().cellHeight();
		return top > m.shape().thickness() * CloudField.SHOWER_TOP_FACTOR ? 0.4F : 0.0F;
	}

	/** Whether a low cloud hangs over this world column. False when Nimbus is off or has no clouds there yet. */
	public static boolean cloudAt(double worldX, double worldZ) {
		if (!enabled()) {
			return false;
		}

		Layer low = INSTANCE.layers[CloudKind.CUMULUS.ordinal()];
		CloudMesher.Mesh m = low.mesh;
		int[] cell = low.cellAt(worldX, worldZ);
		return m != null && cell != null && m.column(cell[0], cell[1]) != 0L;
	}

	/**
	 * The storm over this world column, if any, for lightning: {strength 0..1, bottom y, top y}. Storm
	 * cells of the low clouds (near or far) and the giant cumulonimbus count; null elsewhere.
	 */
	public static float @Nullable [] stormAt(double worldX, double worldZ) {
		if (!enabled()) {
			return null;
		}

		NimbusCloudRenderer self = INSTANCE;
		for (Layer layer : self.layers) {
			boolean giant = layer.kind == CloudKind.CUMULONIMBUS;
			if (!giant && layer.kind != CloudKind.CUMULUS) {
				continue;
			}

			CloudMesher.Mesh m = layer.mesh;
			int[] cell = layer.cellAt(worldX, worldZ);
			if (m == null || cell == null) {
				continue;
			}

			long column = m.column(cell[0], cell[1]);
			if (column == 0L) {
				continue;
			}

			double base = self.deckBottomY + layer.kind.altitude;
			float bottom = (float) (base + Long.numberOfTrailingZeros(column) * m.shape().cellHeight());
			float top = (float) (base + (64 - Long.numberOfLeadingZeros(column)) * m.shape().cellHeight());
			if (giant) {
				// The tower (reaching down to the base) more than the anvil alone.
				return new float[]{(column & 3L) != 0L ? 1.0F : 0.5F, bottom, top};
			}

			int storm = m.storm(cell[0], cell[1]);
			if (storm > 0) {
				return new float[]{Math.min(1.0F, 0.25F + 0.25F * storm), bottom, top};
			}
		}

		return null;
	}

	/** World height of the base of the low clouds, or NaN when Nimbus draws none. */
	public static double deckBottomY() {
		return enabled() ? INSTANCE.deckBottomY : Double.NaN;
	}

	/** The side planes of the view, from the camera's projection and rotation (see {@link #viewPlanes}). */
	private static float @Nullable [] viewPlanes(Minecraft minecraft) {
		var camera = minecraft.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
		if (camera.isPanoramicMode || !camera.initialized) {
			return null;
		}

		Matrix4f m = new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix);
		float[] rows = {
			m.m03() + m.m00(), m.m13() + m.m10(), m.m23() + m.m20(), m.m33() + m.m30(),
			m.m03() - m.m00(), m.m13() - m.m10(), m.m23() - m.m20(), m.m33() - m.m30(),
			m.m03() + m.m01(), m.m13() + m.m11(), m.m23() + m.m21(), m.m33() + m.m31(),
			m.m03() - m.m01(), m.m13() - m.m11(), m.m23() - m.m21(), m.m33() - m.m31()
		};
		for (int p = 0; p < 16; p += 4) {
			float length = (float) Math.sqrt(rows[p] * rows[p] + rows[p + 1] * rows[p + 1] + rows[p + 2] * rows[p + 2]);
			if (!(length > 1.0E-6F)) {
				return null;
			}

			for (int k = 0; k < 4; k++) {
				rows[p + k] /= length;
			}
		}

		return rows;
	}

	/**
	 * Whether a box (camera-relative blocks) may be in view. Planes are pushed out by a few degrees, so
	 * view bobbing and the frame between this test and the draw never cut a visible corner.
	 */
	private boolean boxInView(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
		float[] planes = this.viewPlanes;
		if (planes == null) {
			return true;
		}

		double reach = Math.max(Math.max(Math.abs(minX), Math.abs(maxX)), Math.max(Math.abs(minZ), Math.abs(maxZ)))
			+ Math.max(Math.abs(minY), Math.abs(maxY));
		double slack = 0.06 * reach + 16.0;
		for (int p = 0; p < 16; p += 4) {
			double a = planes[p];
			double b = planes[p + 1];
			double c = planes[p + 2];
			double best = a * (a > 0 ? maxX : minX) + b * (b > 0 ? maxY : minY) + c * (c > 0 ? maxZ : minZ) + planes[p + 3];
			if (best < -slack) {
				return false;
			}
		}

		return true;
	}

	/** How far the sky has sunk this many blocks out from the camera (same as skyDrop in the shaders). */
	/** The lightning for the clouds' shader (see Lightning#uniform). */
	private float[] flashUniform = new float[Lightning.MAX_FLASHES * 4];

	private double skyDrop(double distance) {
		return this.skySlope * ramp(distance - this.skyFlat, this.skyFlat * SKY_KNEE);
	}

	/** 0 before the start, a straight line after it, joined by a parabola over the knee: no crease. */
	private static double ramp(double d, double knee) {
		if (d <= 0.0) {
			return 0.0;
		}

		knee = Math.max(1.0, knee);
		return d < knee ? d * d / (2.0 * knee) : d - 0.5 * knee;
	}

	/**
	 * Debugging aid: the nearest giant cumulonimbus to a world position, as {x, z, height, tower radius,
	 * anvil radius, species ordinal, supercell (1 or 0)} in world blocks, or null.
	 */
	public static double @Nullable [] nearestGiant(double worldX, double worldZ) {
		Layer layer = INSTANCE.layers[CloudKind.CUMULONIMBUS.ordinal()];
		CloudMesher.Mesh m = layer.mesh;
		if (m == null) {
			return null;
		}

		dev.nimbusclouds.client.cloud.CloudField field = new dev.nimbusclouds.client.cloud.CloudField(m.shape(), m.aridity());
		double cx = worldX + layer.spaceOffsetX;
		double cz = worldZ + layer.spaceOffsetZ;
		int ci = (int) Math.floor(cx / dev.nimbusclouds.client.cloud.CloudField.GIANT_SPACING);
		int cj = (int) Math.floor(cz / dev.nimbusclouds.client.cloud.CloudField.GIANT_SPACING);
		double[] best = null;
		double bestDistance = Double.MAX_VALUE;
		for (int dj = -2; dj <= 2; dj++) {
			for (int di = -2; di <= 2; di++) {
				var g = field.giant(ci + di, cj + dj, m.shape().time());
				if (g != null && g.growth() > 0.8 && g.decay() < 0.3) {
					double distance = Math.hypot(g.x() - cx, g.z() - cz);
					if (distance < bestDistance) {
						bestDistance = distance;
						best = new double[]{g.x() - layer.spaceOffsetX, g.z() - layer.spaceOffsetZ, g.height(), g.tower(), g.anvil(), g.species().ordinal(), g.supercell() ? 1 : 0};
					}
				}
			}
		}

		return best;
	}

	/**
	 * Height of the cloud base over a world column: rain starts there, not above. Where there is no
	 * cloud, the base of the cloud level. NaN when Nimbus is off or has no clouds yet.
	 */
	public static double cloudBaseAt(double worldX, double worldZ) {
		if (!enabled()) {
			return Double.NaN;
		}

		Layer low = INSTANCE.layers[CloudKind.CUMULUS.ordinal()];
		CloudMesher.Mesh m = low.mesh;
		int[] cell = low.cellAt(worldX, worldZ);
		if (m == null || cell == null) {
			return Double.NaN;
		}

		long column = m.column(cell[0], cell[1]);
		int lowest = column == 0L ? 0 : Long.numberOfTrailingZeros(column);
		return low.base + lowest * m.shape().cellHeight();
	}

	/**
	 * Hands this frame's low clouds and giant storms to the shadows (see {@link CloudShadows}). The
	 * shadows follow the real sun even when the clouds are not lit by it.
	 */
	private void prepareShadows(boolean on, NimbusConfig config, LightState light, Vec3 cameraPos, double cloudBottom, double seconds) {
		List<CloudShadows.Source> near = new ArrayList<>(2);
		List<CloudShadows.Source> far = new ArrayList<>(2 + FAR_RINGS);
		for (Layer layer : this.layers) {
			CloudMesher.Mesh m = layer.mesh;
			if (!on || m == null || layer.kind != CloudKind.CUMULUS && layer.kind != CloudKind.CUMULONIMBUS) {
				continue;
			}

			CloudShadows.Source source = new CloudShadows.Source(
				m, layer.spaceOffsetX, layer.spaceOffsetZ, layer.base, layer.flowX, layer.flowZ, layer.sinceBuild, (float) config.opacity * layer.kind.opacity
			);
			// The coarse map (for Voxy's or Distant Horizons' terrain) takes the rings of distant clouds too.
			far.add(source);
			if (!layer.far) {
				near.add(source);
			}
		}

		// Where cloud space sits relative to the world: it slides with the wind (see Layer.prepare).
		double windAngle = Math.toRadians(config.windDirection);
		double travelled = config.windSpeed * CloudKind.CUMULUS.windFactor * seconds;
		Minecraft minecraft = Minecraft.getInstance();
		int viewBlocks = minecraft.options.getEffectiveRenderDistance() * 16;
		int lodBlocks = Math.max(DistantHorizonsCompat.renderDistanceBlocks(), VoxyCompat.renderDistanceBlocks());
		this.shadows.prepare(
			on, near.toArray(CloudShadows.Source[]::new), far.toArray(CloudShadows.Source[]::new), cloudBottom + CloudKind.CUMULUS.altitude, light.dirX(),
			light.dirY(), light.dirZ(), light.strength(), cameraPos, -Math.cos(windAngle) * travelled, -Math.sin(windAngle) * travelled, viewBlocks, lodBlocks,
			this.skySlope, this.skyFlat, on ? this.terrainCut.uniform(cameraPos) : new float[4]
		);
	}

	/** Shadows wait to be drawn this frame (the classic translucent world is then drawn after them). */
	/** The factors the game's light map multiplies sky and block light by this frame (see LightmapRenderStateExtractorMixin). */
	public static void noteLightmap(float skyFactor, float blockFactor) {
		CloudShadows.lightmapSky = skyFactor;
		CloudShadows.lightmapBlock = blockFactor;
	}

	public static boolean shadowsPending() {
		NimbusCloudRenderer self = INSTANCE;
		// Over a shader pack they wait for the pack's finished frame (renderOverShaderPack).
		return !self.failed && enabled() && !overShaderPack() && self.shadows.pending();
	}

	/**
	 * Darkens the ground under the clouds in the frame drawn so far (see {@link CloudShadows}): called
	 * after the opaque world, before the translucent one when the game draws that separately.
	 */
	public static void renderShadows(RenderTarget target) {
		NimbusCloudRenderer self = INSTANCE;
		if (self.failed || !enabled() || overShaderPack()) {
			return;
		}

		try {
			if (self.shadows.render(target, self.terrainCut.buffer())) {
				// Glowing beams take no shadow: painted again over it.
				EmissiveRedraw.draw(target);
			}
		} catch (RuntimeException e) {
			// Never take the game (or the clouds) down because of the shadows.
			LOGGER.error("Nimbus Clouds failed to draw the cloud shadows", e);
			self.shadows.release();
		}
	}

	/**
	 * The same over Distant Horizons' picture of its terrain, before it joins the game's (see
	 * {@code DistantHorizonsShadows}): that terrain has its own depth, which the game's never sees.
	 */
	public static void renderShadowsOver(
		GpuTextureView color, GpuTextureView depth, Matrix4fc projection, Matrix4fc modelView, boolean zeroToOne, float emptyDepth
	) {
		NimbusCloudRenderer self = INSTANCE;
		if (self.failed || !enabled()) {
			return;
		}

		try {
			self.shadows.renderOver(color, depth, projection, modelView, zeroToOne, emptyDepth, self.terrainCut.buffer());
		} catch (RuntimeException e) {
			LOGGER.error("Nimbus Clouds failed to draw the cloud shadows over Distant Horizons", e);
			self.shadows.release();
		}
	}

	private void updateSkyShade(NimbusConfig config, LightState light, Vec3 cameraPos, float rain, boolean shadowsOn) {
		float through = 1.0F;
		for (Layer layer : this.layers) {
			if (!layer.far && layer.mesh != null) {
				through *= layer.transmittance(cameraPos, light.dirX(), light.dirY(), light.dirZ());
			}
		}

		float target = 1.0F;
		if (config.cloudShade) {
			// Rain already darkens the sky in vanilla: do not darken it twice.
			target = 1.0F - (shadowsOn ? SHADE_DEPTH_WITH_SHADOWS : SHADE_DEPTH) * (1.0F - 0.6F * rain) * (1.0F - through);
		}

		long now = System.nanoTime();
		float step = Math.min(1.0F, (now - this.lastShadeNanos) / 1.0E9F / SHADE_SECONDS);
		this.lastShadeNanos = now;
		this.skyShade += (target - this.skyShade) * step;
		this.sunThrough += (through - this.sunThrough) * step;
	}

	/** @return the shape for this level now, or null when the level is switched off */
	private static @Nullable CloudShape desiredShape(
		CloudKind kind, long seed, NimbusConfig config, float rain, float thunder, float overcast, float calm, double seconds, LightState light
	) {
		double coverage;
		double stormThreshold = 1.01;
		double thickness;
		int layers;
		switch (kind) {
			case CUMULUS -> {
				// An overcast sky closes up the gaps between the clouds; rain thickens them further.
				coverage = Math.min(1.0, Math.max(config.coverage + rain * 0.25 + thunder * 0.15, lerp(overcast, config.coverage, OVERCAST_COVERAGE)));
				if (config.storms) {
					// The stable air of a dry overcast spell grows no storm cells.
					double frequency = Math.min(1.0, config.stormFrequency + thunder * 0.4) * (1.0 - calm);
					if (frequency > 0.0) {
						stormThreshold = Math.round((1.0 - frequency * 0.42) * 50.0) / 50.0;
					}
				}

				thickness = config.thickness;
				layers = CloudShape.layersFor(config.thickness, config.cellHeight);
			}
			case ALTOCUMULUS -> {
				// Rain comes with a grey altostratus sheet above the low clouds.
				coverage = config.midClouds <= 0.0 ? 0.0 : Math.min(1.0, config.midClouds + Math.max(rain * 0.45, overcast * 0.4));
				thickness = kind.fixedLayers * config.cellHeight;
				layers = kind.fixedLayers;
			}
			case CIRRUS -> {
				coverage = config.highClouds * (1.0 - Math.max(rain * 0.4, overcast * 0.5));
				thickness = config.cellHeight;
				layers = kind.fixedLayers;
			}
			case STRATOSPHERIC -> {
				coverage = config.stratosphericClouds ? 1.0 : 0.0;
				thickness = config.cellHeight;
				layers = kind.fixedLayers;
			}
			default -> {
				coverage = config.giantStorms ? 1.0 : 0.0;
				thickness = config.thickness;
				layers = kind.fixedLayers;
			}
		}

		// Chance of a giant cumulonimbus per cell of its grid: storms and thunder make them common.
		double giants = 0.0;
		if (config.giantStorms && (kind == CloudKind.CUMULUS || kind == CloudKind.CUMULONIMBUS)) {
			giants = Math.round(Math.min(1.0, 0.15 + 0.8 * config.stormFrequency + rain * 0.15 + thunder * 0.5) * (1.0 - calm) * 20.0) / 20.0;
		}

		if (coverage <= 0.0) {
			return null;
		}

		double time = 0.0;
		if (config.evolutionSpeed > 0.0) {
			time = Math.floor(seconds / EVOLUTION_STEP_SECONDS) * EVOLUTION_STEP_SECONDS * config.evolutionSpeed / 600.0;
		}

		return new CloudShape(
			kind.seed(seed),
			config.cellWidth * kind.widthScale,
			config.cellHeight * kind.heightScale,
			layers,
			Math.round(coverage * 50.0) / 50.0,
			thickness,
			stormThreshold,
			time,
			light.meshX(),
			light.meshY(),
			light.meshZ(),
			// The wind pattern is sampled every step even when shapes do not evolve: it keeps moving.
			Math.floor(seconds / EVOLUTION_STEP_SECONDS) * EVOLUTION_STEP_SECONDS,
			config.windVariation,
			config.convergence,
			kind,
			Math.toRadians(config.windDirection),
			giants
		);
	}

	/** The same clouds in bigger voxels, for the distant mesh. */
	private static CloudShape coarser(CloudShape s, int cellWidth, int cellHeight) {
		return new CloudShape(
			s.seed(), cellWidth, cellHeight, CloudShape.layersFor(s.thickness(), cellHeight), s.coverage(), s.thickness(), s.stormThreshold(),
			s.time(), s.lightX(), s.lightY(), s.lightZ(), s.windTime(), s.windVariation(), s.convergence(), s.kind(), s.windAngle(), s.giantStorms()
		);
	}

	/** One cloud level: its mesh, the faces around the camera, and their GPU buffers. */
	private final class Layer {
		final CloudKind kind;
		/** The distant, coarse low clouds: a ring around the detailed mesh (or around the ring before). */
		final boolean far;
		/** Which ring of distant clouds, counting out from the detailed mesh (-1 for the levels themselves). */
		final int ring;
		/** Where this ring starts, in blocks: the edge of the mesh inside it. */
		int nearBlocks;
		/** Vanilla's cloud range in blocks: fog closer than this means something restricts sight. */
		float vanillaRange;
		/** False for the detailed low clouds while the distant mesh carries them on. */
		boolean fadesOut = true;
		/** Distance over which haze builds up: the whole reach of this level. */
		float hazeBlocks;
		/** Cloud space minus world space at the last prepare, local wind at the camera included. */
		double spaceOffsetX;
		double spaceOffsetZ;
		/** How far the local wind at the camera has carried the columns since the mesh's step began, and how long ago that was. */
		float flowX;
		float flowZ;
		float sinceBuild;
		double base;
		@Nullable MappableRingBuffer ubo;
		@Nullable MappableRingBuffer meshBuffer;
		@Nullable MappableRingBuffer insideBuffer;
		CloudMesher.@Nullable Mesh mesh;
		@Nullable CompletableFuture<Built> pending;
		/** Curtains of rain under this level, seen from afar (low clouds and giant storms only). */
		RainShafts.Faces rain = RainShafts.Faces.EMPTY;
		@Nullable MappableRingBuffer rainBuffer;
		@Nullable MappableRingBuffer rainUbo;
		int rainFaces;
		int pendingRevision = -1;
		int builtRevision = -1;
		int meshFaces;
		/** The last of {@link #meshFaces}: voxels fading in or out, drawn after the rest without writing depth. */
		int fadingFaces;
		int insideFaces;
		/** Ranges (first face, face count) of the solid and the fading faces that may be in view. */
		int[] solidRanges = new int[64];
		int solidRangeCount;
		int[] fadingRanges = new int[64];
		int fadingRangeCount;
		/** Faces of this frame's ranges, for debugging. */
		int drawnFaces;
		CloudMesher.@Nullable Mesh insideMesh;
		/** The mesh of the previous shape step: the current one fades from it to its own shape. */
		CloudMesher.@Nullable Mesh fadeFrom;
		int insideX = Integer.MIN_VALUE;
		int insideY = Integer.MIN_VALUE;
		int insideZ = Integer.MIN_VALUE;
		boolean cameraInsideCloud;
		float insideAmount;
		long lastInsideNanos = System.nanoTime();
		volatile long lastBuildMillis = -1L;

		Layer(CloudKind kind, int ring) {
			this.kind = kind;
			this.ring = ring;
			this.far = ring >= 0;
		}

		void prepare(
			NimbusConfig config, CloudShape shape, int color, LightState light, double base, int radiusBlocks, int nearBlocks, Vec3 cameraPos,
			double seconds
		) {
			this.nearBlocks = nearBlocks;
			double windAngle = Math.toRadians(config.windDirection);
			double speed = config.windSpeed * this.kind.windFactor;
			double cloudSpaceX = cameraPos.x - Math.cos(windAngle) * speed * seconds;
			double cloudSpaceZ = cameraPos.z - Math.sin(windAngle) * speed * seconds;
			int radius = Math.min(
				CloudMesher.MAX_RADIUS, Math.max(4, (int) Math.ceil(radiusBlocks * this.kind.radiusFactor / shape.cellWidth()))
			);
			int camCellX = (int) Math.floor(cloudSpaceX / shape.cellWidth());
			int camCellZ = (int) Math.floor(cloudSpaceZ / shape.cellWidth());
			// The distant mesh leaves out what the detailed one covers (overlapping it by less than a voxel).
			int innerRadius = this.far ? Math.max(0, (int) Math.floor((double) nearBlocks / shape.cellWidth())) : 0;

			if (this.pending != null && this.pending.isDone()) {
				CompletableFuture<Built> done = this.pending;
				this.pending = null;
				this.upload(done.join());
			}

			CloudMesher.Mesh current = this.mesh;
			double drift = REBUILD_DRIFT_BLOCKS * shape.cellWidth() / config.cellWidth;
			boolean stale = current == null
				|| this.builtRevision != NimbusConfig.revision()
				|| !current.shape().equals(shape)
				|| current.radius() != radius
				|| current.innerRadius() != innerRadius
				|| Math.abs(camCellX - current.centerX()) * shape.cellWidth() > drift
				|| Math.abs(camCellZ - current.centerZ()) * shape.cellWidth() > drift;
			if (stale && this.pending == null) {
				int revision = NimbusConfig.revision();
				// Heights are copied here, on the render thread; the heavy terrain work happens on the worker.
				boolean giant = this.kind == CloudKind.CUMULONIMBUS;
				double terrainBlocks = radius * (double) shape.cellWidth() + TerrainContext.PART_WIDTH;
				// The distant rings get the ground map, in cells about as wide as their voxels (resampled on the worker).
				boolean reacts = config.terrainInteraction && (this.kind == CloudKind.CUMULUS || giant);
				GroundMap.Grid ground = reacts && this.far ? GroundMap.INSTANCE.grid() : GroundMap.Grid.EMPTY;
				int groundCell = Math.max(GroundMap.CELL, shape.cellWidth());
				double camX = cameraPos.x;
				double camZ = cameraPos.z;
				TerrainGrid nearGrid = reacts && !this.far
					? TerrainHeightCache.INSTANCE.snapshot(
						cameraPos.x, cameraPos.z, giant ? Math.min(terrainBlocks, GIANT_TERRAIN_BLOCKS) : terrainBlocks, TERRAIN_FADE_IN_MILLIS
					)
					: TerrainGrid.EMPTY;
				// Where cloud space sat over the world when this mesh's wind step began.
				double windOffsetX = Math.cos(windAngle) * speed * shape.windTime();
				double windOffsetZ = Math.sin(windAngle) * speed * shape.windTime();
				double windX = Math.cos(windAngle) * speed;
				double windZ = Math.sin(windAngle) * speed;
				AridityGrid dryLand = AridityMap.INSTANCE.grid();
				Aridity aridity = config.dryBiomes > 0.0 && !dryLand.isEmpty() && this.kind.thinsOverDryLand()
					? new Aridity(dryLand, windOffsetX, windOffsetZ, config.dryBiomes)
					: null;
				CloudMesher.Mesh fadeFrom = this.fadeBase(current, shape);
				boolean withRain = config.distantRain && (this.kind == CloudKind.CUMULUS || this.kind == CloudKind.CUMULONIMBUS);
				Aridity land = withRain && !dryLand.isEmpty() ? new Aridity(dryLand, windOffsetX, windOffsetZ, 0.0) : null;
				// Distant curtains, further apart the further the ring (see RainShafts.build).
				int rainSlices = this.far ? Math.min(FAR_RAIN_SLICES_MAX, RainShafts.SLICE_BLOCKS << this.ring + 1) : RainShafts.SLICE_BLOCKS;
				this.pending = CompletableFuture.supplyAsync(() -> {
					long start = System.nanoTime();
					TerrainGrid terrainGrid = ground.isEmpty() ? nearGrid : ground.coarse(camX, camZ, terrainBlocks, groundCell);
					TerrainContext terrain = terrainGrid.isEmpty()
						? null
						: TerrainContext.create(terrainGrid, windOffsetX, windOffsetZ, base, shape.thickness(), windX, windZ);
					CloudMesher.Mesh built = CloudMesher.build(shape, camCellX, camCellZ, radius, innerRadius, terrain, aridity, fadeFrom);
					RainShafts.Faces rain = withRain ? RainShafts.build(built, this.kind == CloudKind.CUMULONIMBUS, land, rainSlices) : RainShafts.Faces.EMPTY;
					this.lastBuildMillis = (System.nanoTime() - start) / 1_000_000L;
					return new Built(built, rain);
				}, NimbusCloudRenderer.this.worker);
				this.pendingRevision = revision;
			}

			if (current == null) {
				this.meshFaces = 0;
				this.solidRangeCount = 0;
				this.fadingRangeCount = 0;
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

			this.spaceOffsetX = cloudSpaceX - flowX - cameraPos.x;
			this.spaceOffsetZ = cloudSpaceZ - flowZ - cameraPos.z;
			this.flowX = flowX;
			this.flowZ = flowZ;
			this.sinceBuild = sinceBuild;
			this.base = base;

			// The camera is always in the distant mesh's hole: it has no faces around the camera.
			if (!this.far) this.updateInsideFaces(
				current,
				(int) Math.floor((cloudSpaceX - flowX) / cellWidth) - current.centerX(),
				(int) Math.floor((cameraPos.y - base) / cellHeight),
				(int) Math.floor((cloudSpaceZ - flowZ) / cellWidth) - current.centerZ()
			);

			// Inside a cloud, nearby voxels turn see-through over about half a second, so the player is never blind.
			long now = System.nanoTime();
			float step = Math.min(1.0F, (now - this.lastInsideNanos) / 1.0E9F / INSIDE_FADE_SECONDS);
			this.lastInsideNanos = now;
			this.insideAmount += ((this.cameraInsideCloud ? 1.0F : 0.0F) - this.insideAmount) * step;

			if (this.meshFaces > 0 || this.insideFaces > 0) {
				this.writeUniforms(config, color, light, current, cloudSpaceX, cloudSpaceZ, (float) (base - cameraPos.y), sinceBuild, flowX, flowZ);
			}

			if (this.meshFaces > 0) {
				this.cull(current, cloudSpaceX, cloudSpaceZ, cameraPos.y, sinceBuild);
			} else {
				this.solidRangeCount = 0;
				this.fadingRangeCount = 0;
			}

			if (this.rainFaces > 0) {
				this.writeRainUniforms(config, color, light, current, cloudSpaceX, cloudSpaceZ, (float) (base - cameraPos.y), cameraPos.y, sinceBuild);
			}
		}

		/**
		 * The mesh of the step before the shape being built: the current mesh when the new one starts a
		 * new step, the one before it when only the camera moved. Null when they cannot be compared.
		 */
		private CloudMesher.@Nullable Mesh fadeBase(CloudMesher.@Nullable Mesh current, CloudShape shape) {
			CloudMesher.Mesh base = current != null && current.shape().windTime() < shape.windTime() ? current : this.fadeFrom;
			if (base == null || !shapeMorph) {
				return null;
			}

			CloudShape old = base.shape();
			double gap = shape.windTime() - old.windTime();
			boolean comparable = old.cellWidth() == shape.cellWidth() && old.cellHeight() == shape.cellHeight() && old.kind() == shape.kind()
				&& gap > 0.0 && gap <= EVOLUTION_STEP_SECONDS + 0.5;
			return comparable ? base : null;
		}

		private void upload(Built result) {
			CloudMesher.Mesh built = result.mesh();
			if (this.mesh != null && built.shape().windTime() > this.mesh.shape().windTime()) {
				this.fadeFrom = this.mesh;
			}

			this.uploadRain(result.rain());
			int bytes = built.byteLength();
			if (this.meshBuffer == null || this.meshBuffer.size() < bytes) {
				if (this.meshBuffer != null) {
					this.meshBuffer.close();
				}

				int capacity = CloudMesher.align4(Math.max(64 * 1024, (int) (bytes * 1.25)));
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
			this.fadingFaces = built.fadingFaces();
			this.builtRevision = this.pendingRevision;
			this.insideMesh = null;
		}

		private void uploadRain(RainShafts.Faces rain) {
			this.rain = rain;
			this.rainFaces = rain.count();
			int bytes = rain.byteLength();
			if (bytes == 0) {
				return;
			}

			if (this.rainBuffer == null || this.rainBuffer.size() < bytes) {
				if (this.rainBuffer != null) {
					this.rainBuffer.close();
				}

				this.rainBuffer = new MappableRingBuffer(() -> "Nimbus rain shafts", USAGE_TEXEL, Math.max(16 * 1024, (int) (bytes * 1.25)));
			}

			this.rainBuffer.rotate();
			try (GpuBufferSlice.MappedView view = this.rainBuffer.currentBuffer().map(false, true)) {
				view.data().put(rain.data(), 0, bytes);
			}
		}

		private void writeRainUniforms(
			NimbusConfig config, int color, LightState light, CloudMesher.Mesh current, double cloudSpaceX, double cloudSpaceZ, float relativeBottom,
			double cameraY, float sinceBuild
		) {
			CloudShape shape = current.shape();
			if (this.rainUbo == null) {
				this.rainUbo = new MappableRingBuffer(() -> "Nimbus rain UBO", USAGE_UBO, UBO_SIZE);
			}

			// Rain reaches the ground; beyond the loaded world the sea level stands in for it.
			Minecraft minecraft = Minecraft.getInstance();
			double ground = Math.min(minecraft.level == null ? 63 : minecraft.level.getSeaLevel(), cameraY) - 8.0;
			double windAngle = Math.toRadians(config.windDirection);
			double slant = 0.1 + 0.08 * Math.min(1.0, config.windSpeed / 3.0);
			float seconds = (float) ((System.nanoTime() / 1.0E9) % 3600.0);
			float[] terrain = NimbusCloudRenderer.this.terrainUniform;
			try (GpuBufferSlice.MappedView view = this.rainUbo.currentBuffer().map(false, true)) {
				Std140Builder.intoBuffer(view.data())
					.putVec4(ARGB.vector4fFromARGB32(color))
					.putVec4(
						(float) (current.centerX() * (double) shape.cellWidth() - cloudSpaceX),
						relativeBottom,
						(float) (current.centerZ() * (double) shape.cellWidth() - cloudSpaceZ),
						(float) (ground - cameraY)
					)
					.putVec4(shape.cellWidth(), shape.cellHeight(), shape.cellWidth(), this.rain.sliceBlocks())
					.putVec4(light.dirX(), light.dirY(), light.dirZ(), light.strength())
					.putVec4(light.sunset())
					.putVec4(light.tint().x(), light.tint().y(), light.tint().z(), this.fadesOut ? (float) current.radius() * shape.cellWidth() : 0.0F)
					.putIVec4(current.flow() == null ? 0 : current.flow().origin(), FlowGrid.SPACING, current.flow() == null ? 0 : current.flow().side(), this.rain.flowOffset())
					.putVec4(sinceBuild, seconds, (float) (Math.cos(windAngle) * slant), (float) (Math.sin(windAngle) * slant))
					.putVec4((float) config.opacity, this.hazeBlocks, this.vanillaRange, RAIN_EXTINCTION)
					.putVec4(terrain[0], terrain[1], terrain[2], terrain[3])
					.putVec4(NimbusCloudRenderer.this.skySlope, 0.0F, 0.0F, NimbusCloudRenderer.this.skyFlat);
			}
		}

		boolean hasRainToDraw() {
			return this.rainFaces > 0 && this.rainBuffer != null && this.rainUbo != null && this.mesh != null;
		}

		void drawRain(RenderPass renderPass) {
			renderPass.setUniform("CloudInfo", this.rainUbo.currentBuffer());
			renderPass.setUniform("CloudFaces", this.rainBuffer.currentBuffer());
			renderPass.drawIndexed(6 * this.rainFaces, 1, 0, 0, 0);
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

		private void writeUniforms(
			NimbusConfig config, int color, LightState light, CloudMesher.Mesh current, double cloudSpaceX, double cloudSpaceZ, float relativeBottom,
			float sinceBuild, float flowX, float flowZ
		) {
			CloudShape shape = current.shape();
			Vector4f cloudColor = ARGB.vector4fFromARGB32(color);
			if (this.ubo == null) {
				this.ubo = new MappableRingBuffer(() -> "Nimbus cloud UBO", USAGE_UBO, UBO_SIZE);
			}

			float[] terrain = NimbusCloudRenderer.this.terrainUniform;
			try (GpuBufferSlice.MappedView view = this.ubo.currentBuffer().map(false, true)) {
				Std140Builder info = Std140Builder.intoBuffer(view.data());
				info
					.putVec4(cloudColor)
					.putVec4(
						(float) (current.centerX() * (double) shape.cellWidth() - cloudSpaceX),
						relativeBottom,
						(float) (current.centerZ() * (double) shape.cellWidth() - cloudSpaceZ),
						(float) config.opacity * this.kind.opacity
					)
					.putVec4(shape.cellWidth(), shape.cellHeight(), shape.cellWidth(), this.vanillaRange)
					.putVec4(light.dirX(), light.dirY(), light.dirZ(), light.strength())
					.putVec4(light.sunset())
					.putVec4(light.tint().x(), light.tint().y(), light.tint().z(), this.fadesOut ? (float) current.radius() * shape.cellWidth() : 0.0F)
					.putIVec4(
						current.flow() == null ? 0 : current.flow().origin(),
						FlowGrid.SPACING,
						current.flow() == null ? 0 : current.flow().side(),
						current.flowOffset()
					)
					.putVec4(sinceBuild, flowX, flowZ, this.insideAmount)
					.putVec4(this.kind.iridescence, this.kind.softShading, this.hazeBlocks, this.kind.ordinal())
					.putVec4(terrain[0], terrain[1], terrain[2], terrain[3])
					.putIVec4(current.stormOffset(), current.stormSide(), current.settleOffset(), 0)
					.putVec4(NimbusCloudRenderer.this.skySlope, current.centerX(), current.centerZ(), NimbusCloudRenderer.this.skyFlat);
				float[] flashes = NimbusCloudRenderer.this.flashUniform;
				for (int f = 0; f < Lightning.MAX_FLASHES; f++) {
					info.putVec4(flashes[f * 4], flashes[f * 4 + 1], flashes[f * 4 + 2], flashes[f * 4 + 3]);
				}

				info.putVec4(NimbusCloudRenderer.this.sunThrough, 0.0F, 0.0F, 0.0F);
			}
		}

		boolean hasSomethingToDraw() {
			return this.ubo != null && (this.meshFaces > 0 || this.insideFaces > 0);
		}

		void draw(RenderPass renderPass) {
			renderPass.setUniform("CloudInfo", this.ubo.currentBuffer());
			if (this.solidRangeCount > 0 && this.meshBuffer != null) {
				renderPass.setUniform("CloudFaces", this.meshBuffer.currentBuffer());
				for (int k = 0; k < 2 * this.solidRangeCount; k += 2) {
					renderPass.drawIndexed(6 * this.solidRanges[k + 1], 1, 6 * this.solidRanges[k], 0, 0);
				}
			}

			if (this.insideFaces > 0 && this.insideBuffer != null) {
				renderPass.setUniform("CloudFaces", this.insideBuffer.currentBuffer());
				renderPass.drawIndexed(6 * this.insideFaces, 1, 0, 0, 0);
			}
		}

		boolean hasFadingToDraw() {
			return this.ubo != null && this.meshBuffer != null && this.fadingRangeCount > 0;
		}

		/** The voxels fading in or out over the current shape step, after every solid face. */
		void drawFading(RenderPass renderPass) {
			renderPass.setUniform("CloudInfo", this.ubo.currentBuffer());
			renderPass.setUniform("CloudFaces", this.meshBuffer.currentBuffer());
			for (int k = 0; k < 2 * this.fadingRangeCount; k += 2) {
				renderPass.drawIndexed(6 * this.fadingRanges[k + 1], 1, 6 * this.fadingRanges[k], 0, 0);
			}
		}

		/**
		 * Picks the faces that may be seen: sectors of the ring outside the view are skipped, and in each
		 * the faces turned away from the camera (their sort order makes those a run at one end of their
		 * group). The wind moves faces a little between rebuilds: positions are compared with a margin.
		 */
		private void cull(CloudMesher.Mesh m, double cloudSpaceX, double cloudSpaceZ, double cameraY, float sinceBuild) {
			CloudShape shape = m.shape();
			double cw = shape.cellWidth();
			double ch = shape.cellHeight();
			double camX = cloudSpaceX / cw - m.centerX();
			double camZ = cloudSpaceZ / cw - m.centerZ();
			double camY = (cameraY - this.base) / ch;
			double speed = m.flow() == null ? 0.0 : m.flow().maxSpeed();
			int margin = 2 + (int) Math.ceil(2.0 * speed * sinceBuild / cw);
			int solidEnd = this.meshFaces - Math.min(this.fadingFaces, this.meshFaces);
			this.solidRangeCount = 0;
			this.fadingRangeCount = 0;
			this.drawnFaces = 0;
			for (int part = 0; part < 2; part++) {
				for (int sector = 0; sector <= CloudMesher.SECTORS; sector++) {
					double outer;
					if (sector == CloudMesher.SECTORS) {
						outer = m.discRadius() + margin;
					} else {
						outer = (m.radius() + 1 + margin) / Math.cos(Math.PI / CloudMesher.SECTORS);
						double inner = Math.max(0.0, Math.max(m.discRadius(), m.innerRadius() - 1) - margin);
						if (!this.sectorInView(sector, inner, outer, camX, camY, camZ, cw, ch)) {
							continue;
						}
					}

					// Seen from below, the sky cone tilts distant undersides towards a camera a little
					// above them (see skyDrop): allow for its slope over the sector's reach.
					double reach = (outer + Math.hypot(camX, camZ)) * cw;
					double tilt = NimbusCloudRenderer.this.skySlope * reach / ch;
					for (int dir = 0; dir < 6; dir++) {
						int lo = 0;
						int hi = m.keySpan();
						switch (dir) {
							case 0 -> lo = (int) Math.floor(camY - tilt) - 1;
							case 1 -> hi = (int) Math.ceil(camY) + 1;
							case 2 -> lo = m.axisCoord(dir, (int) Math.floor(camZ) - margin);
							case 3 -> hi = m.axisCoord(dir, (int) Math.ceil(camZ) + margin);
							case 4 -> lo = m.axisCoord(dir, (int) Math.floor(camX) - margin);
							default -> hi = m.axisCoord(dir, (int) Math.ceil(camX) + margin);
						}

						if (lo >= hi) {
							continue;
						}

						int first = m.rangeStart(part, sector, dir, lo);
						int end = m.rangeStart(part, sector, dir, hi);
						if (part == 0) {
							end = Math.min(end, solidEnd);
						}

						if (end > first) {
							this.addRange(part, first, end - first);
						}
					}
				}
			}
		}

		private boolean sectorInView(int sector, double inner, double outer, double camX, double camY, double camZ, double cw, double ch) {
			double a0 = -Math.PI + sector * 2.0 * Math.PI / CloudMesher.SECTORS;
			double a1 = a0 + 2.0 * Math.PI / CloudMesher.SECTORS;
			double minX = Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
			for (double a : new double[] {a0, a1}) {
				for (double r : new double[] {inner, outer}) {
					double x = (r * Math.cos(a) - camX) * cw;
					double z = (r * Math.sin(a) - camZ) * cw;
					minX = Math.min(minX, x);
					maxX = Math.max(maxX, x);
					minZ = Math.min(minZ, z);
					maxZ = Math.max(maxZ, z);
				}
			}

			double drop = NimbusCloudRenderer.this.skyDrop(outer * cw + Math.hypot(camX, camZ) * cw);
			double minY = -camY * ch - drop - ch;
			double maxY = (Long.SIZE - camY) * ch + ch;
			return NimbusCloudRenderer.this.boxInView(minX, minY, minZ, maxX, maxY, maxZ);
		}

		private void addRange(int part, int first, int count) {
			this.drawnFaces += count;
			int[] ranges = part == 0 ? this.solidRanges : this.fadingRanges;
			int n = part == 0 ? this.solidRangeCount : this.fadingRangeCount;
			if (n > 0 && ranges[2 * n - 2] + ranges[2 * n - 1] == first) {
				ranges[2 * n - 1] += count;
				return;
			}

			if (2 * n + 2 > ranges.length) {
				ranges = Arrays.copyOf(ranges, ranges.length * 2);
				if (part == 0) {
					this.solidRanges = ranges;
				} else {
					this.fadingRanges = ranges;
				}
			}

			ranges[2 * n] = first;
			ranges[2 * n + 1] = count;
			if (part == 0) {
				this.solidRangeCount = n + 1;
			} else {
				this.fadingRangeCount = n + 1;
			}
		}

		boolean holdsResources() {
			return this.ubo != null || this.meshBuffer != null || this.insideBuffer != null || this.mesh != null || this.pending != null
				|| this.rainBuffer != null || this.rainUbo != null;
		}

		void release() {
			this.pending = null;
			this.builtRevision = -1;
			this.close();
		}

		void close() {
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

			if (this.rainBuffer != null) {
				this.rainBuffer.close();
				this.rainBuffer = null;
			}

			if (this.rainUbo != null) {
				this.rainUbo.close();
				this.rainUbo = null;
			}

			this.mesh = null;
			this.fadeFrom = null;
			this.insideMesh = null;
			this.meshFaces = 0;
			this.solidRangeCount = 0;
			this.fadingRangeCount = 0;
			this.fadingFaces = 0;
			this.insideFaces = 0;
			this.rain = RainShafts.Faces.EMPTY;
			this.rainFaces = 0;
		}

		/** Mesh column under a world position, as {x, z} relative to the mesh centre; null without a mesh. */
		int @Nullable [] cellAt(double worldX, double worldZ) {
			CloudMesher.Mesh m = this.mesh;
			if (m == null) {
				return null;
			}

			int cw = m.shape().cellWidth();
			return new int[]{
				(int) Math.floor((worldX + this.spaceOffsetX) / cw) - m.centerX(), (int) Math.floor((worldZ + this.spaceOffsetZ) / cw) - m.centerZ()
			};
		}

		/**
		 * How much light gets through this level from the given direction, 0..1: a few rays from
		 * around the camera march through the voxels (a soft edge, like a penumbra).
		 */
		float transmittance(Vec3 camera, float dirX, float dirY, float dirZ) {
			CloudMesher.Mesh m = this.mesh;
			if (m == null || dirY < 0.05F) {
				return 1.0F;
			}

			CloudShape shape = m.shape();
			int cw = shape.cellWidth();
			int ch = shape.cellHeight();
			int first = Math.max(0, (int) Math.floor((camera.y - this.base) / ch));
			if (first >= shape.layers()) {
				return 1.0F;
			}

			float sum = 0.0F;
			for (int[] offset : SHADE_SAMPLES) {
				double sx = camera.x + offset[0] + this.spaceOffsetX;
				double sz = camera.z + offset[1] + this.spaceOffsetZ;
				int filled = 0;
				for (int y = first; y < shape.layers(); y++) {
					double along = (this.base + (y + 0.5) * ch - camera.y) / dirY;
					int cx = (int) Math.floor((sx + dirX * along) / cw) - m.centerX();
					int cz = (int) Math.floor((sz + dirZ * along) / cw) - m.centerZ();
					if ((m.column(cx, cz) >>> y & 1L) != 0L) {
						filled++;
					}
				}

				// Each voxel crossed lets through about 70% of the light, more for thin layers.
				sum += (float) Math.pow(0.7, filled * ch / 4.0 * this.kind.opacity);
			}

			return sum / SHADE_SAMPLES.length;
		}

		String describe() {
			CloudMesher.Mesh m = this.mesh;
			return this.kind.name().toLowerCase(Locale.ROOT) + (this.far ? "_far" + this.ring : "") + ":" + this.meshFaces + "~" + this.fadingFaces + ">" + this.drawnFaces + (this.rainFaces > 0 ? "+rain" + this.rainFaces : "") + (this.pending != null ? "*" : "")
				+ (m == null ? "" : "/" + this.lastBuildMillis + "ms" + (this.far ? "@" + m.radius() * m.shape().cellWidth() + "b" : ""));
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
	record LightState(
		float dirX, float dirY, float dirZ, float meshX, float meshY, float meshZ, float strength, Vector3f tint, Vector4f sunset
	) {
	}

	static LightState computeLight(Minecraft minecraft, boolean sunLighting, float partialTicks, float rain) {
		if (!sunLighting) {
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

	private static double lerp(double t, double a, double b) {
		return a + (b - a) * t;
	}

	private static float smoothstep(float edge0, float edge1, float x) {
		float t = Math.max(0.0F, Math.min(1.0F, (x - edge0) / (edge1 - edge0)));
		return t * t * (3.0F - 2.0F * t);
	}

	private boolean hasSomethingToDraw() {
		if (this.failed) {
			return false;
		}

		for (Layer layer : this.layers) {
			if (layer.hasSomethingToDraw()) {
				return true;
			}
		}

		return false;
	}

	public void render(final RenderPass renderPass) {
		if (this.hasSomethingToDraw()) {
			renderPass.pushDebugGroup(() -> "Nimbus Clouds");
			RenderSystem.bindDefaultUniforms(renderPass);
			this.draw(renderPass, NimbusPipelines.CLOUDS, NimbusPipelines.FADING_CLOUDS, NimbusPipelines.RAIN_SHAFTS, null);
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

			this.draw(renderPass, pipeline, pipeline, NimbusPipelines.OIT_RAIN_SHAFTS.getPipeline(stage), null);
		}
	}

	/** @param sky the shader pack's sky (see {@link SkyProbe}), for the pack's cloud pipelines; null otherwise */
	private void draw(
		RenderPass renderPass, RenderPipeline pipeline, RenderPipeline fadingPipeline, RenderPipeline rainPipeline, @Nullable GpuTextureView sky
	) {
		GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrixCopy());
		GpuSampler linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
		RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		renderPass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
		renderPass.setUniform("DynamicTransforms", dynamicTransforms);
		renderPass.setUniform("CloudTerrain", this.terrainCut.buffer());
		if (sky != null) {
			renderPass.setUniform("SkyProbe", sky, linear);
		}
		renderPass.setIndexBuffer(indices.getBuffer(), indices.type());
		renderPass.setVertexBuffer(0, null);
		boolean timed = profiling;
		if (timed) this.gpuTimer.begin(renderPass);
		for (Layer layer : this.drawOrder) {
			if (layer.hasSomethingToDraw()) {
				layer.draw(renderPass);
				if (timed) this.gpuTimer.mark(renderPass, layer.far && layer.kind == CloudKind.CUMULUS ? 5 : layer.kind.ordinal());
			}
		}

		// Voxels in the middle of a shape change, over the solid clouds: depth-tested, not writing depth.
		boolean fadingPipelineSet = false;
		for (Layer layer : this.drawOrder) {
			if (layer.hasFadingToDraw()) {
				if (!fadingPipelineSet) {
					renderPass.setPipeline(RenderSystem.getCompiledPipeline(fadingPipeline));
					renderPass.setUniform("DynamicTransforms", dynamicTransforms);
					renderPass.setUniform("CloudTerrain", this.terrainCut.buffer());
					if (sky != null) {
						renderPass.setUniform("SkyProbe", sky, linear);
					}
					fadingPipelineSet = true;
				}

				layer.drawFading(renderPass);
			}
		}

		if (timed) this.gpuTimer.mark(renderPass, 6);

		// Rain under the clouds, after them: it does not hide what is behind it from the depth test.
		boolean rainPipelineSet = false;
		for (Layer layer : this.layers) {
			if (layer.hasRainToDraw()) {
				if (!rainPipelineSet) {
					renderPass.setPipeline(RenderSystem.getCompiledPipeline(rainPipeline));
					renderPass.setUniform("DynamicTransforms", dynamicTransforms);
					renderPass.setUniform("CloudTerrain", this.terrainCut.buffer());
					if (sky != null) {
						renderPass.setUniform("SkyProbe", sky, linear);
					}
					rainPipelineSet = true;
				}

				layer.drawRain(renderPass);
			}
		}

		if (timed) this.gpuTimer.mark(renderPass, 7);
	}

	/** Debugging aid: GPU time per level and CPU time of the per-frame preparation (needs {@link #profiling}). */
	public String timings() {
		return this.gpuTimer.describe() + String.format(Locale.ROOT, " prepareCpu=%.2fms ", this.prepareNanos / 1.0e6) + this.shadows.timings();
	}

	/** One-line summary for debugging and the automated test (details of the low level, faces of all). */
	public String debugState() {
		Layer low = this.layers[CloudKind.CUMULUS.ordinal()];
		CloudMesher.Mesh m = low.mesh;
		StringBuilder levels = new StringBuilder();
		for (Layer layer : this.layers) {
			levels.append(levels.isEmpty() ? "" : ",").append(layer.describe());
		}

		return String.format(Locale.ROOT, "shade=%.2f localRain=%.2f ", this.skyShade, dev.nimbusclouds.client.weather.LocalWeather.debugLocalRain()) + "faces=" + low.meshFaces + " inside=" + low.insideFaces + " inCloud=" + low.cameraInsideCloud
			+ String.format(Locale.ROOT, "/%.2f", low.insideAmount) + " pending=" + (low.pending != null) + " failed=" + this.failed
			+ " levels=" + levels
			+ (m == null ? " mesh=none" : " center=" + m.centerX() + "," + m.centerZ() + " radius=" + m.radius() + " shape=" + m.shape())
			+ (m != null && m.flow() != null ? " " + m.flow().stats() : "")
			+ (m != null && m.terrain() != null ? " terrain=" + m.terrain().describe() : " terrain=none")
			+ " " + AridityMap.INSTANCE.grid().describe() + (m != null && m.aridity() != null ? " meshDry" : "")
			+ " " + GroundMap.INSTANCE.grid().describe() + " farView=" + FarViewCompat.renderDistanceBlocks()
			+ String.format(Locale.ROOT, " skySlope=%.4f skyFlat=%.0f", this.skySlope, this.skyFlat)
			+ " " + WeatherTransition.describe() + " " + Lightning.describe() + " " + dev.nimbusclouds.client.weather.DistantRainSound.describe()
			+ " buildMs=" + low.lastBuildMillis + " shadows=" + this.shadows.describe() + " lastPrepare=" + this.lastPrepareInfo;
	}

	/**
	 * Debugging aid: writes a top-down map of the current mesh's clouds over a square of the world.
	 * Brightness is cloud top height, yellow means the base was lifted, red marks ground that reaches the clouds;
	 * open sky is blue over wet land and sand-coloured over dry land.
	 */
	/** Debugging aid: the voxels above a square of the world next to their shadow (see {@link CloudShadows#writeDebugMap}). */
	public void writeShadowMap(java.nio.file.Path file, int worldX0, int worldZ0, int sizeBlocks) throws java.io.IOException {
		this.shadows.writeDebugMap(file, worldX0, worldZ0, sizeBlocks);
	}

	public void writeTopMap(java.nio.file.Path file, int worldX0, int worldZ0, int sizeBlocks) throws java.io.IOException {
		CloudMesher.Mesh m = this.layers[CloudKind.CUMULUS.ordinal()].mesh;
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
		dev.nimbusclouds.client.cloud.CloudField field = new dev.nimbusclouds.client.cloud.CloudField(shape, m.aridity());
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
				boolean dry = AridityMap.INSTANCE.grid().at(worldX, worldZ) > 0.5;
				if (mask == 0L) {
					// Sand where the land is dry.
					rgb = dry ? 0xD2B97A : 0x6688CC;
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

	public void endFrame() {
		for (Layer layer : this.layers) {
			if (layer.ubo != null) {
				layer.ubo.rotate();
			}
		}

		// Clouds switched off (by the player or another mod): vanilla stops calling prepare, so free the meshes.
		if (System.nanoTime() - this.lastPrepareNanos > IDLE_RELEASE_NANOS && this.holdsResources()) {
			this.release();
		}
	}

	/** Called by vanilla when resources reload: build fresh meshes, keep drawing the old ones meanwhile. */
	public void markForRebuild() {
		for (Layer layer : this.layers) {
			layer.builtRevision = -1;
		}
	}

	@Override
	public void close() {
		for (Layer layer : this.layers) {
			layer.close();
		}

		this.terrainCut.close();
		this.shadows.close();
		this.gpuTimer.close();
		SkyHorizon.close();
		VolumetricFog.INSTANCE.close();
	}
}
