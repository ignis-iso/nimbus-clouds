package dev.nimbusclouds.client.render;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.jspecify.annotations.Nullable;

/**
 * Things that give off their own light (the solid core of beacon and end gateway beams) drawn once
 * more right after the cloud shadows, over their own pixels: the shadow pass darkens everything the
 * opaque world drew, and a glowing beam must not dim when a cloud passes. The game drew them already
 * (they keep their place in the depth), so this only repaints them; with the same geometry and the
 * same pipeline they land on exactly the same pixels.
 */
public final class EmissiveRedraw {
	private record Part(PoseStack.Pose pose, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer geometry) {
	}

	private static final List<Part> PARTS = new ArrayList<>();
	private static @Nullable ByteBufferBuilder bytes;

	private EmissiveRedraw() {
	}

	/** A part submitted this frame (called on the render thread while the frame is being submitted). */
	public static void record(PoseStack.Pose pose, RenderType renderType, SubmitNodeCollector.CustomGeometryRenderer geometry) {
		if (PARTS.size() < 1024) {
			PARTS.add(new Part(pose, renderType, geometry));
		}
	}

	/** Forgets this frame's parts (at the end of the world's drawing). */
	public static void clear() {
		PARTS.clear();
	}

	/** Repaints this frame's parts into the target (after the shadows were drawn into it). */
	static void draw(RenderTarget target) {
		if (PARTS.isEmpty() || target.getDepthTextureView() == null) {
			return;
		}

		if (bytes == null) {
			bytes = new ByteBufferBuilder(4096);
		}

		List<RenderType> types = new ArrayList<>();
		for (Part part : PARTS) {
			if (!types.contains(part.renderType())) {
				types.add(part.renderType());
			}
		}

		for (RenderType type : types) {
			BufferBuilder builder = new BufferBuilder(bytes, type.primitiveTopology(), type.format());
			for (Part part : PARTS) {
				if (part.renderType() == type) {
					part.geometry().render(part.pose(), builder);
				}
			}

			try (MeshData mesh = builder.build()) {
				if (mesh == null) {
					continue;
				}

				int indexCount = mesh.drawState().indexCount();
				PreparedRenderType prepared = type.prepare();
				RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(type.primitiveTopology());
				GpuBuffer indexBuffer = indices.getBuffer(indexCount);
				try (GpuBuffer vertices = RenderSystem.getDevice().createBuffer(() -> "Nimbus emissive redraw", 32, mesh.vertexBuffer());
					 RenderPass pass = RenderSystem.getDevice()
						 .createCommandEncoder()
						 .createRenderPass(
							 () -> "Emissive (after cloud shadows)", RenderPassLayouts.COLOR_DEPTH, target.getColorTextureView(), Optional.empty(),
							 target.getDepthTextureView(), OptionalDouble.empty()
						 )) {
					var pipeline = prepared.pipelineProvider().apply(null);
					if (pipeline == null) {
						continue;
					}

					pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass()));
					RenderSystem.bindDefaultUniforms(pass);
					pass.setUniform("DynamicTransforms", prepared.dynamicTransforms());
					for (PreparedRenderType.Texture texture : prepared.textures()) {
						pass.setUniform(texture.name(), texture.textureView(), texture.sampler());
					}

					pass.setVertexBuffer(0, vertices.slice());
					pass.setIndexBuffer(indexBuffer, indices.type());
					pass.drawIndexed(indexCount, 1, 0, 0, 0);
				}
			}
		}
	}
}
