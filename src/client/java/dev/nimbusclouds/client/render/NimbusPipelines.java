package dev.nimbusclouds.client.render;

import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.resources.Identifier;

/**
 * Render pipelines for the volumetric clouds. They mirror vanilla's cloud pipelines (same
 * bind groups, blending and OIT stages) but use this mod's shaders and face format.
 */
public final class NimbusPipelines {
	private static final Identifier SHADER = Identifier.fromNamespaceAndPath("nimbusclouds", "core/volumetric_clouds");

	private static final RenderPipeline.Snippet SNIPPET = RenderPipeline.builder(RenderPipelines.MATRICES_FOG_SNIPPET)
		.withVertexShader(SHADER)
		.withFragmentShader(SHADER)
		.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
		.withDepthStencilState(DepthStencilState.DEFAULT)
		.buildSnippet();

	private static final RenderPipeline.Snippet OIT_SNIPPET = RenderPipeline.builder()
		.withVertexShader(SHADER)
		.withFragmentShader(SHADER)
		.withPrimitiveTopology(PrimitiveTopology.QUADS)
		.withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
		.withBindGroupLayout(BindGroupLayouts.FOG)
		.withBindGroupLayout(BindGroupLayouts.CLOUD_INFO)
		.buildSnippet();

	public static final RenderPipeline CLOUDS = RenderPipelines.register(
		RenderPipeline.builder(SNIPPET).withLocation(Identifier.fromNamespaceAndPath("nimbusclouds", "pipeline/volumetric_clouds")).build()
	);

	public static final OitPipelineSet OIT_CLOUDS = RenderPipelines.register(
		OitPipelineSet.builder("nimbusclouds_volumetric_clouds", RenderPipeline.builder(OIT_SNIPPET))
			.withDepthBoundsModifier(depthBounds -> depthBounds.withDepthStencilState(DepthStencilState.DEFAULT))
			.build()
	);

	private NimbusPipelines() {
	}

	/** Forces class loading so the pipelines are registered before the game precompiles shaders. */
	public static void init() {
	}
}
