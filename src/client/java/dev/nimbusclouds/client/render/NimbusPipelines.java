package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import java.util.Optional;
import net.minecraft.resources.Identifier;

/**
 * Render pipelines for the volumetric clouds. They mirror vanilla's cloud pipelines (same
 * bind groups, blending and OIT stages) but use this mod's shaders and face format.
 */
public final class NimbusPipelines {
	private static final Identifier SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/volumetric_clouds");

	/** Heights of the terrain around the camera (see TerrainCut): nothing is drawn below them. */
	private static final BindGroupLayout TERRAIN = BindGroupLayout.builder()
		.withUniform("CloudTerrain", UniformType.TEXEL_BUFFER, GpuFormat.R16_SINT)
		.build();

	/**
	 * Like vanilla's CLOUD_INFO, but the faces are read four bytes at a time: a face is two reads
	 * instead of eight, which matters with millions of vertices.
	 */
	private static final BindGroupLayout CLOUD_INFO = BindGroupLayout.builder()
		.withUniform("CloudInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("CloudFaces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA8_SINT)
		.build();

	private static final RenderPipeline.Snippet SNIPPET = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
		.withVertexShader(SHADER)
		.withFragmentShader(SHADER)
		.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(CLOUD_INFO)
		.withBindGroupLayout(TERRAIN)
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.buildSnippet();

	private static final RenderPipeline.Snippet OIT_SNIPPET = RenderPipeline.builder()
		.withVertexShader(SHADER)
		.withFragmentShader(SHADER)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
		.withBindGroupLayout(BindGroupLayouts.FOG)
		.withBindGroupLayout(CLOUD_INFO)
		.withBindGroupLayout(TERRAIN)
		.buildSnippet();

	private static final Identifier RAIN_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/rain_shafts");

	/** Curtains of rain: seen from both sides, and they write no depth (the rain behind still shows). */
	private static final RenderPipeline.Snippet RAIN_SNIPPET = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
		.withVertexShader(RAIN_SHADER)
		.withFragmentShader(RAIN_SHADER)
		.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
		.withBindGroupLayout(TERRAIN)
		.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
		.withCull(false)
		.buildSnippet();

	private static final RenderPipeline.Snippet OIT_RAIN_SNIPPET = RenderPipeline.builder()
		.withVertexShader(RAIN_SHADER)
		.withFragmentShader(RAIN_SHADER)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
		.withBindGroupLayout(BindGroupLayouts.FOG)
		.withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
		.withBindGroupLayout(TERRAIN)
		.withCull(false)
		.buildSnippet();

	public static final RenderPipeline RAIN_SHAFTS = RenderPipelines.register(
		RenderPipeline.builder(RAIN_SNIPPET).withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/rain_shafts")).build()
	);

	public static final OitPipelineSet OIT_RAIN_SHAFTS = RenderPipelines.register(
		OitPipelineSet.builder("nimbusclouds_rain_shafts", RenderPipeline.builder(OIT_RAIN_SNIPPET)).build()
	);

	public static final RenderPipeline CLOUDS = RenderPipelines.register(
		RenderPipeline.builder(SNIPPET).withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds")).build()
	);

	/** Voxels fading in or out: drawn after the solid ones, depth-tested but not writing depth. */
	public static final RenderPipeline FADING_CLOUDS = RenderPipelines.register(
		RenderPipeline.builder(SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds_fading"))
			.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
			.build()
	);

	public static final OitPipelineSet OIT_CLOUDS = RenderPipelines.register(
		OitPipelineSet.builder("nimbusclouds_volumetric_clouds", RenderPipeline.builder(OIT_SNIPPET))
			.withDepthBoundsModifier(depthBounds -> depthBounds.withDepthStencilState(DepthStencilState.DEFAULT))
			.build()
	);

	/** The sky of a shader pack's frame (see SkyProbe), read by the clouds drawn over the pack. */
	private static final BindGroupLayout PACK_SKY = BindGroupLayout.builder()
		.withUniform("SkyProbe", UniformType.COMBINED_IMAGE_SAMPLER)
		.build();

	/** {@link #CLOUDS} over a shader pack: coloured by the pack's sky instead of the game's. */
	public static final RenderPipeline PACK_CLOUDS = RenderPipelines.register(
		RenderPipeline.builder(SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds_pack"))
			.withShaderDefine("PACK_SKY")
			.withBindGroupLayout(PACK_SKY)
			.build()
	);

	/** {@link #FADING_CLOUDS} over a shader pack. */
	public static final RenderPipeline PACK_FADING_CLOUDS = RenderPipelines.register(
		RenderPipeline.builder(SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds_fading_pack"))
			.withShaderDefine("PACK_SKY")
			.withBindGroupLayout(PACK_SKY)
			.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
			.build()
	);

	/** {@link #RAIN_SHAFTS} over a shader pack. */
	public static final RenderPipeline PACK_RAIN_SHAFTS = RenderPipelines.register(
		RenderPipeline.builder(RAIN_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/rain_shafts_pack"))
			.withShaderDefine("PACK_SKY")
			.withBindGroupLayout(PACK_SKY)
			.build()
	);

	private static final Identifier PROBE_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/sky_probe");
	private static final ColorTargetState PROBE_TARGET = new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);

	/** The sky pixels of the pack's frame, averaged over a grid on the screen (see SkyProbe). */
	public static final RenderPipeline SKY_PROBE = RenderPipelines.register(
		RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/sky_probe"))
			.withVertexShader(PROBE_SHADER)
			.withFragmentShader(PROBE_SHADER)
			.withBindGroupLayout(BindGroupLayout.builder()
				.withUniform("ProbeColor", UniformType.COMBINED_IMAGE_SAMPLER)
				.withUniform("ProbeDepth", UniformType.COMBINED_IMAGE_SAMPLER)
				.build())
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(PROBE_TARGET)
			.build()
	);

	/** The parts of the probe without sky filled from around them, plus its summary row. */
	public static final RenderPipeline SKY_PROBE_FILL = RenderPipelines.register(
		RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/sky_probe_fill"))
			.withVertexShader(PROBE_SHADER)
			.withFragmentShader(Identifier.fromNamespaceAndPath("nimbusclouds", "core/sky_probe_fill"))
			.withBindGroupLayout(BindGroupLayout.builder().withUniform("ProbeRaw", UniformType.COMBINED_IMAGE_SAMPLER).build())
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(PROBE_TARGET)
			.build()
	);

	private static final Identifier SHADOW_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/cloud_shadows");

	/** The world's depth, the maps of the clouds' shadow near and far (see CloudShadows) and the terrain heights. */
	private static final BindGroupLayout SHADOWS = BindGroupLayout.builder()
		.withUniform("DepthSampler", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("CloudShadowInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("CloudShadowMap", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.withUniform("CloudShadowFar", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.withUniform("CloudShadowMapBefore", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.withUniform("CloudShadowFarBefore", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.withUniform("SkyHeights", UniformType.TEXEL_BUFFER, GpuFormat.R16_SINT)
		.withUniform("LightVolume", UniformType.TEXEL_BUFFER, GpuFormat.R8_UINT)
		.build();

	/**
	 * Shadows of the clouds on the ground: a full-screen triangle that multiplies the picture by the
	 * light left under the clouds (the alpha stays). No depth attachment: the depth is read instead.
	 */
	public static final RenderPipeline CLOUD_SHADOWS = RenderPipelines.register(
		RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/cloud_shadows"))
			.withVertexShader(SHADOW_SHADER)
			.withFragmentShader(SHADOW_SHADER)
			.withBindGroupLayout(SHADOWS)
			.withBindGroupLayout(TERRAIN)
			.withColorTargetState(new ColorTargetState(new BlendFunction(BlendFactor.ZERO, BlendFactor.SRC_COLOR, BlendFactor.ZERO, BlendFactor.ONE)))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build()
	);

	// ---- Volumetric fog (see VolumetricFog) ----

	private static final Identifier FOG_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/volumetric_fog");

	/**
	 * The fog's settings, the scene's depth (read, not attached), the map of the voxel columns, the box
	 * of openings near the camera and the noise that breaks the fog into banks.
	 */
	private static final BindGroupLayout FOG_INFO = BindGroupLayout.builder()
		.withUniform("FogInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("DepthSampler", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("FogColumns", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("FogOpenings", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("FogNoise", UniformType.COMBINED_IMAGE_SAMPLER)
		.build();

	/**
	 * One triangle over the screen, blended over the colour only (no depth attachment, the depth is
	 * sampled). The shader adds up the light of every voxel along the ray, already multiplied by how
	 * much of it shows, so the blend is premultiplied.
	 */
	public static final RenderPipeline VOLUMETRIC_FOG = RenderPipelines.register(
		RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_fog"))
			.withVertexShader(FOG_SHADER)
			.withFragmentShader(FOG_SHADER)
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
			.withBindGroupLayout(FOG_INFO)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			// Into its own half-size target, cleared first: nothing to blend with, colour and coverage both kept.
			.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_ALL))
			.build()
	);

	private static final Identifier FOG_UPSAMPLE_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/fog_upsample");

	/** The fog's settings (for the depth convention), the scene's depth and the half-size fog. */
	private static final BindGroupLayout FOG_UPSAMPLE_INFO = BindGroupLayout.builder()
		.withUniform("FogInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("DepthSampler", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("FogHalf", UniformType.COMBINED_IMAGE_SAMPLER)
		.build();

	/** The half-size fog brought up to the screen, depth-aware, and blended over the colour (premultiplied). */
	public static final RenderPipeline FOG_UPSAMPLE = RenderPipelines.register(
		RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/fog_upsample"))
			.withVertexShader(FOG_UPSAMPLE_SHADER)
			.withFragmentShader(FOG_UPSAMPLE_SHADER)
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(FOG_UPSAMPLE_INFO)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
			.build()
	);

	// ---- Voxy's terrain depth over a shader pack (see LodDepthMerge) ----

	private static final Identifier LOD_DEPTH_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/lod_depth_merge");

	private static final BindGroupLayout LOD_DEPTH_INFO = BindGroupLayout.builder()
		.withUniform("LodDepthInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("LodDepth", UniformType.COMBINED_IMAGE_SAMPLER)
		.build();

	/** Writes depth only, where it is closer than the game's (the game's depth is reversed: closer is greater). */
	public static final RenderPipeline LOD_DEPTH_MERGE = RenderPipelines.register(
		RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/lod_depth_merge"))
			.withVertexShader(LOD_DEPTH_SHADER)
			.withFragmentShader(LOD_DEPTH_SHADER)
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(LOD_DEPTH_INFO)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
			.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true))
			.build()
	);

	private NimbusPipelines() {
	}

	/** Forces class loading so the pipelines are registered before the game precompiles shaders. */
	public static void init() {
	}
}
