package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.CloudMesher;
import com.cloudscape.common.ModCompat;
import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudRenderer;
import com.cloudscape.render.CloudOpaquePipeline;
import com.cloudscape.render.OptiFineCompat;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTranslucentRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client glue for MC 26.x. The mod is environment=client, so this
 * never loads on servers.
 * <p>
 * Draws into the main level pass right after translucent terrain; if the
 * improved-translucency (OIT) mode skips that hook, the translucent-features
 * hook picks it up. A per-frame stamp makes sure we draw exactly once.
 */
@Environment(EnvType.CLIENT)
public class CloudscapeFabricClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    public static final CloudSettings SETTINGS = FabricConfig.load();
    private static CloudRenderer renderer;
    private static long lastFrameStamp = -1L;

    @Override
    public void onInitializeClient() {
        CloudOpaquePipeline.get();
        CloudOpaquePipeline.edgeDepthPrepass();
        CloudOpaquePipeline.edgeTranslucent();
        if (OptiFineCompat.detected() && SETTINGS.respectOptiFine) {
            LOGGER.info("[PixlSky] OptiFine detected - standing aside so its own custom clouds render. Set respectOptiFine=false in config/pixlsky.json to override.");
        }
        if (ModCompat.isShaderModLoaded() && SETTINGS.shaderSupport) {
            LOGGER.info("[PixlSky] Iris / Oculus detected - pipeline mapping and shadow-pass guard enabled.");
        }
        if (ModCompat.isDistantHorizonsLoaded() && SETTINGS.distantHorizonsSupport) {
            LOGGER.info("[PixlSky] Distant Horizons detected - LOD horizon and cloud coordination enabled.");
        }
        if (ModCompat.isVoxyLoaded() && SETTINGS.voxySupport) {
            LOGGER.info("[PixlSky] Voxy detected - LOD horizon compatibility enabled.");
        }
        LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.register(CloudscapeFabricClient::render);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.register(CloudscapeFabricClient::render);
    }

    private static void render(LevelTranslucentRenderContext ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        LevelRenderState state = ctx.levelState();
        if (state == null || state.cameraRenderState == null || !state.cameraRenderState.initialized) {
            return;
        }
        long stamp = state.gameTime * 1000L + (long) (state.worldPartialTicks * 1000f);
        if (stamp == lastFrameStamp) {
            return; // the sibling hook already drew this frame
        }
        lastFrameStamp = stamp;

        if (renderer == null) {
            renderer = new CloudRenderer(BufferMesh::new, () -> SETTINGS);
        }
        renderer.render(ctx.renderPass(), ctx.oitStage(), state, level);
    }
}
