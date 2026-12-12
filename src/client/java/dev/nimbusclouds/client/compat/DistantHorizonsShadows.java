package dev.nimbusclouds.client.compat;

import com.mojang.logging.LogUtils;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthDirection;
import com.seibel.distanthorizons.api.enums.config.EDhApiDepthRange;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiBlazeTextureWrapper;
import com.seibel.distanthorizons.api.interfaces.render.IDhApiRenderProxy;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeApplyShaderRenderEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiCancelableEventParam;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.DhApiResult;
import com.seibel.distanthorizons.api.objects.math.DhApiMat4f;
import dev.nimbusclouds.client.render.NimbusCloudRenderer;
import org.joml.Matrix4f;
import org.slf4j.Logger;

/**
 * Cloud shadows on Distant Horizons' terrain. DH draws its terrain into a picture and a depth of
 * its own and only then copies the picture into the game's, so the game's depth never knows where
 * that terrain is and the shadow pass over the finished frame would miss it. Instead the pass runs
 * once more on DH's picture, with DH's depth and projection, just before DH copies it over (its
 * own fog is already in it). Any failure turns this off for the session; the rest of the game and
 * DH carry on. Voxy needs none of this without a shader pack: it writes its terrain into the game's depth (with one, see LodDepthMerge).
 */
public final class DistantHorizonsShadows {
	private static final Logger LOGGER = LogUtils.getLogger();
	private static boolean broken;

	private DistantHorizonsShadows() {
	}

	/** Call once at start-up, and only when DH is loaded (see {@link DistantHorizonsCompat#loaded()}). */
	public static void register() {
		try {
			DhApi.events.bind(DhApiBeforeApplyShaderRenderEvent.class, new DhApiBeforeApplyShaderRenderEvent() {
				@Override
				public void beforeRender(DhApiCancelableEventParam<DhApiRenderParam> event) {
					DistantHorizonsShadows.beforeRender(event.value);
				}
			});
		} catch (LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not hook into Distant Horizons: no cloud shadows on its terrain", e);
		}
	}

	private static void beforeRender(DhApiRenderParam param) {
		if (broken || param == null) {
			return;
		}

		try {
			IDhApiRenderProxy proxy = DhApi.Delayed.renderProxy;
			if (proxy == null) {
				return;
			}

			GpuTextureView color = view(proxy.getDhColorTextureBlazeWrapper());
			GpuTextureView depth = view(proxy.getDhDepthTextureBlazeWrapper());
			if (color == null || depth == null) {
				return;
			}

			EDhApiDepthDirection direction = proxy.getDepthDirection();
			NimbusCloudRenderer.renderShadowsOver(
				color, depth, joml(param.dhProjectionMatrix), joml(param.dhModelViewMatrix), proxy.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE,
				direction.farDepth
			);
		} catch (LinkageError | RuntimeException e) {
			broken = true;
			LOGGER.warn("Nimbus Clouds could not draw cloud shadows on Distant Horizons' terrain; they stay off there", e);
		}
	}

	/** The texture view inside one of DH's texture wrappers ({GpuTexture, GpuTextureView, GpuSampler}), or null. */
	private static GpuTextureView view(DhApiResult<IDhApiBlazeTextureWrapper> result) {
		if (result == null || !result.success || result.payload == null) {
			return null;
		}

		Object wrapped = result.payload.getWrappedMcObject();
		if (wrapped instanceof Object[] parts) {
			for (Object part : parts) {
				if (part instanceof GpuTextureView view) {
					return view;
				}
			}
		}

		return wrapped instanceof GpuTextureView view ? view : null;
	}

	/** DH's matrices name their elements row first (m01: row 0, column 1); JOML takes them column by column. */
	private static Matrix4f joml(DhApiMat4f m) {
		return new Matrix4f(
			m.m00, m.m10, m.m20, m.m30,
			m.m01, m.m11, m.m21, m.m31,
			m.m02, m.m12, m.m22, m.m32,
			m.m03, m.m13, m.m23, m.m33
		);
	}
}
