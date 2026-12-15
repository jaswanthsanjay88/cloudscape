package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudRenderer;
import com.cloudscape.render.CloudOpaquePipeline;
import com.cloudscape.render.OptiFineCompat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTerrainRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTranslucentRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Fabric client glue for MC 26.x. The mod is environment=client, so this
 * never loads on servers.
 * <p>
 * Draws into the main level pass right after translucent terrain; if the
 * improved-translucency (OIT) mode skips that hook, the translucent-features
 * hook picks it up. When an Iris shaderpack is active in classic transparency,
 * Fabric's translucent hooks still carry a closed pre-translucent RenderPass
 * in Phase.OPAQUE, so we defer to AFTER_RENDER_PASS and open a fresh
 * COLOR_DEPTH pass in Iris's active Phase.TRANSLUCENT context.
 */
@Environment(EnvType.CLIENT)
public class CloudscapeFabricClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    public static final CloudSettings SETTINGS = FabricConfig.load();
    private static CloudRenderer renderer;
    private static boolean renderedThisFrame;

    @Override
    public void onInitializeClient() {
        CloudOpaquePipeline.get();
        CloudOpaquePipeline.edgeDepthPrepass();
        CloudOpaquePipeline.edgeTranslucent();
        if (ModCompat.isShaderModLoaded() && CloudOpaquePipeline.hasShaderCloudsFormat()) {
            CloudOpaquePipeline.shaderCore();
            CloudOpaquePipeline.shaderEdgeDepthPrepass();
            CloudOpaquePipeline.shaderEdgeTranslucent();
        }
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
        LevelRenderEvents.BEFORE_RENDER_PASS.register(ctx -> renderedThisFrame = false);
        LevelRenderEvents.AFTER_TRANSLUCENT_TERRAIN.register(CloudscapeFabricClient::renderTranslucent);
        LevelRenderEvents.AFTER_TRANSLUCENT_FEATURES.register(CloudscapeFabricClient::renderTranslucent);
        LevelRenderEvents.AFTER_RENDER_PASS.register(CloudscapeFabricClient::renderAfterPass);
    }

    private static void renderTranslucent(LevelTranslucentRenderContext ctx) {
        if (renderedThisFrame) {
            return;
        }
        // Under Iris + classic transparency, Fabric passes a closed OPAQUE pass here.
        // Defer to AFTER_RENDER_PASS where Iris has already entered Phase.TRANSLUCENT.
        if (ctx.oitStage() == null && ModCompat.isShaderPackInUse()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        LevelRenderState state = ctx.levelState();
        if (state == null || state.cameraRenderState == null || !state.cameraRenderState.initialized) {
            return;
        }
        renderedThisFrame = true;
        ensureRenderer();
        renderer.render(ctx.renderPass(), ctx.oitStage(), state, level);
    }

    private static void renderAfterPass(LevelTerrainRenderContext ctx) {
        if (renderedThisFrame || !ModCompat.isShaderPackInUse()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.gameRenderer.useImprovedTransparency()) {
            return; // OIT executes after AFTER_RENDER_PASS and renders in renderTranslucent
        }
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        LevelRenderState state = ctx.levelState();
        if (state == null || state.cameraRenderState == null || !state.cameraRenderState.initialized) {
            return;
        }
        renderedThisFrame = true;
        ensureRenderer();
        if (!renderer.shouldDrawFrame(level)) {
            return;
        }
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main == null || main.getColorTextureView() == null || main.getDepthTextureView() == null) {
            return;
        }
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                () -> "PixlSky Clouds",
                RenderPassLayouts.COLOR_DEPTH,
                main.getColorTextureView(),
                Optional.empty(),
                main.getDepthTextureView(),
                OptionalDouble.empty())) {
            RenderSystem.bindDefaultUniforms(pass);
            renderer.render(pass, null, state, level);
        }
    }

    private static void ensureRenderer() {
        if (renderer == null) {
            renderer = new CloudRenderer(BufferMesh::new, () -> SETTINGS);
        }
    }
}
