package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudRenderer;
import com.cloudscape.render.CloudOpaquePipeline;
import com.cloudscape.render.OptiFineCompat;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelTranslucentRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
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
 * Draws into the main level pass after translucent terrain/features when no shader
 * pack is active. When an Iris shader pack is active, {@link LevelRendererPostIrisMixin}
 * invokes {@link #renderPostIris(LevelRenderState, GpuBufferSlice)} after Iris finishes
 * composite/final post-processing so clouds are depth-tested against scene terrain and
 * never wiped by finalPassRenderer or discarded by pack gbuffers_clouds.
 */
@Environment(EnvType.CLIENT)
public class CloudscapeFabricClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    public static final CloudSettings SETTINGS = FabricConfig.load();
    private static CloudRenderer renderer;
    private static ProjectionMatrixBuffer postProjectionBuffer;
    private static boolean renderedThisFrame;

    @Override
    public void onInitializeClient() {
        CloudOpaquePipeline.get();
        CloudOpaquePipeline.edgeDepthPrepass();
        CloudOpaquePipeline.edgeTranslucent();
        if (ModCompat.isShaderModLoaded()) {
            CloudOpaquePipeline.postCore();
            CloudOpaquePipeline.postEdgeDepthPrepass();
            CloudOpaquePipeline.postEdgeTranslucent();
            if (CloudOpaquePipeline.hasShaderCloudsFormat()) {
                CloudOpaquePipeline.shaderCore();
                CloudOpaquePipeline.shaderEdgeDepthPrepass();
                CloudOpaquePipeline.shaderEdgeTranslucent();
            }
        }
        if (OptiFineCompat.detected() && SETTINGS.respectOptiFine) {
            LOGGER.info("[PixlSky] OptiFine detected - standing aside so its own custom clouds render. Set respectOptiFine=false in config/pixlsky.json to override.");
        }
        if (ModCompat.isShaderModLoaded() && SETTINGS.shaderSupport) {
            LOGGER.info("[PixlSky] Iris / Oculus detected - shader cloud coordination and post-composite rendering enabled.");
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
    }

    private static void renderTranslucent(LevelTranslucentRenderContext ctx) {
        if (renderedThisFrame) {
            return;
        }
        // When an Iris shader pack is active, wait for LevelRendererPostIrisMixin so
        // clouds draw after Iris finalPassRenderer instead of being discarded/overwritten.
        if (SETTINGS.shaderSupport && ModCompat.isShaderPackInUse()) {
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
        renderer.render(ctx.renderPass(), ctx.oitStage(), state, level, false);
    }

    /** Renders PixlSky onto mainRenderTarget right after Iris finalizes its post-processing pass. */
    public static void renderPostIris(LevelRenderState state, GpuBufferSlice worldFog) {
        if (renderedThisFrame || !SETTINGS.shaderSupport || !ModCompat.isShaderPackInUse()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        if (state == null || state.cameraRenderState == null
                || !state.cameraRenderState.initialized
                || state.cameraRenderState.projectionMatrix == null) {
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
        if (postProjectionBuffer == null) {
            postProjectionBuffer = new ProjectionMatrixBuffer("pixlsky_post_projection");
        }

        GpuBufferSlice prevProj = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType prevProjType = RenderSystem.getProjectionType();
        GpuBufferSlice prevFog = RenderSystem.getShaderFog();
        try {
            GpuBufferSlice levelProj = postProjectionBuffer.getBuffer(state.cameraRenderState.projectionMatrix);
            if (levelProj != null) {
                RenderSystem.setProjectionMatrix(levelProj, ProjectionType.PERSPECTIVE);
            }
            if (worldFog != null) {
                RenderSystem.setShaderFog(worldFog);
            }
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "PixlSky Post-Shader Clouds",
                    RenderPassLayouts.COLOR_DEPTH,
                    main.getColorTextureView(),
                    Optional.empty(),
                    main.getDepthTextureView(),
                    OptionalDouble.empty())) {
                RenderSystem.bindDefaultUniforms(pass);
                renderer.render(pass, null, state, level, true);
            }
        } finally {
            if (prevProj != null && prevProjType != null) {
                RenderSystem.setProjectionMatrix(prevProj, prevProjType);
            }
            if (prevFog != null) {
                RenderSystem.setShaderFog(prevFog);
            }
        }
    }

    private static void ensureRenderer() {
        if (renderer == null) {
            renderer = new CloudRenderer(BufferMesh::new, () -> SETTINGS);
        }
    }
}
