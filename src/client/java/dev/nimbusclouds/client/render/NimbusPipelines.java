package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import java.util.Optional;
import net.minecraft.resources.Identifier;

/**
 * Render pipelines for the volumetric clouds. They mirror vanilla's cloud pipelines (same bind
 * groups and blending) but use this mod's shaders and face format. With improved transparency the
 * game draws clouds into their own target and blends that into the frame itself, so no OIT
 * variants are needed.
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

	public static final RenderPipeline RAIN_SHAFTS = RenderPipeline.builder(RAIN_SNIPPET)
		.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/rain_shafts"))
		.build();

	public static final RenderPipeline CLOUDS = RenderPipeline.builder(SNIPPET)
		.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds"))
		.build();

	/** Voxels fading in or out: drawn after the solid ones, depth-tested but not writing depth. */
	public static final RenderPipeline FADING_CLOUDS = RenderPipeline.builder(SNIPPET)
		.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds_fading"))
		.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
		.build();

	private static final Identifier SHADOW_SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/cloud_shadows");

	/** The world's depth, the maps of the clouds' shadow near and far (see CloudShadows) and the terrain heights. */
	private static final BindGroupLayout SHADOWS = BindGroupLayout.builder()
		.withUniform("DepthSampler", UniformType.COMBINED_IMAGE_SAMPLER)
		.withUniform("CloudShadowInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("CloudShadowMap", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.withUniform("CloudShadowFar", UniformType.TEXEL_BUFFER, GpuFormat.R8_UNORM)
		.build();

	/**
	 * Shadows of the clouds on the ground: a full-screen triangle that multiplies the picture by the
	 * light left under the clouds (the alpha stays). No depth attachment: the depth is read instead.
	 */
	public static final RenderPipeline CLOUD_SHADOWS = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/cloud_shadows"))
			.withVertexShader(SHADOW_SHADER)
			.withFragmentShader(SHADOW_SHADER)
			.withBindGroupLayout(SHADOWS)
			.withBindGroupLayout(TERRAIN)
			.withColorTargetState(new ColorTargetState(new BlendFunction(BlendFactor.ZERO, BlendFactor.SRC_COLOR, BlendFactor.ZERO, BlendFactor.ONE)))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.build();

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
	public static final RenderPipeline VOLUMETRIC_FOG = RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_fog"))
			.withVertexShader(FOG_SHADER)
			.withFragmentShader(FOG_SHADER)
			.withBindGroupLayout(BindGroupLayouts.PROJECTION)
			.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
			.withBindGroupLayout(FOG_INFO)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
			.withColorTargetState(new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA), ColorTargetState.WRITE_COLOR))
			.build();

	private NimbusPipelines() {
	}

	/** Forces class loading early. The game compiles each pipeline the first time a pass uses it. */
	public static void init() {
	}
}
