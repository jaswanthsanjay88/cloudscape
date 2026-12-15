package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudQuads;
import com.cloudscape.render.OptiFineCompat;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric client glue for MC 26.3. The mod is environment=client, so this
 * never loads on servers.
 * <p>
 * MC 26.3 exposes no immediate-mode RenderPass to mods, so clouds go through
 * the vanilla submit system instead: COLLECT_SUBMITS fires once per frame
 * during submit collection, and CloudQuads pushes a camera-relative batch of
 * unlit debug-quads into the translucent custom-geometry phase.
 */
@Environment(EnvType.CLIENT)
public class CloudscapeFabricClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    public static final CloudSettings SETTINGS = FabricConfig.load();
    private static CloudQuads quads;
    private static long lastFrameStamp = -1L;

    @Override
    public void onInitializeClient() {
        if (OptiFineCompat.detected() && SETTINGS.respectOptiFine) {
            LOGGER.info("[PixlSky] OptiFine detected - standing aside so its own custom clouds render. Set respectOptiFine=false in config/pixlsky.json to override.");
        }
        if (ModCompat.isShaderModLoaded() && SETTINGS.shaderSupport) {
            LOGGER.info("[PixlSky] Iris / Oculus detected - shader compatibility enabled.");
        }
        if (ModCompat.isDistantHorizonsLoaded() && SETTINGS.distantHorizonsSupport) {
            LOGGER.info("[PixlSky] Distant Horizons detected - LOD horizon and cloud coordination enabled.");
        }
        if (ModCompat.isVoxyLoaded() && SETTINGS.voxySupport) {
            LOGGER.info("[PixlSky] Voxy detected - LOD horizon compatibility enabled.");
        }
        LevelRenderEvents.COLLECT_SUBMITS.register(CloudscapeFabricClient::render);
    }

    private static void render(LevelRenderContext ctx) {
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
            return; // COLLECT_SUBMITS fires once per frame; guard anyway
        }
        lastFrameStamp = stamp;

        if (quads == null) {
            quads = new CloudQuads(BufferMesh::new, () -> SETTINGS);
        }
        quads.render(ctx, level);
    }
}
