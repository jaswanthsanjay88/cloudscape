package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudRenderer;
import com.cloudscape.render.OptiFineCompat;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fabric client glue. The mod is environment=client, so this never loads on servers. */
@Environment(EnvType.CLIENT)
public class CloudscapeFabricClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    public static final CloudSettings SETTINGS = FabricConfig.load();
    private static CloudRenderer renderer;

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
        // Vanilla clouds draw right after translucent geometry; mirror that position.
        WorldRenderEvents.AFTER_TRANSLUCENT.register(CloudscapeFabricClient::render);
    }

    private static void render(WorldRenderContext ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null || ctx.matrixStack() == null) {
            return;
        }
        if (renderer == null) {
            renderer = new CloudRenderer(BufferMesh::new, () -> SETTINGS);
        }
        renderer.render(level, ctx.camera(), ctx.matrixStack(), ctx.projectionMatrix());
    }
}
