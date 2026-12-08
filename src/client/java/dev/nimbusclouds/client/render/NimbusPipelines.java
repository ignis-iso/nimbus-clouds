package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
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

	private NimbusPipelines() {
	}

	/** Forces class loading early. The game compiles each pipeline the first time a pass uses it. */
	public static void init() {
	}
}
