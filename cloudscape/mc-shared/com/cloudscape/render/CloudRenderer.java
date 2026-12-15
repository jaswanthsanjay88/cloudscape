package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Loader-neutral render loop. Called once per frame by the loader adapter;
 * everything below is shared verbatim between Forge and Fabric.
 */
public final class CloudRenderer {

    public interface SettingsSource {
        CloudSettings get();
    }

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;

    public CloudRenderer(CloudEngine.MeshFactory factory, SettingsSource settings) {
        this.engine = new CloudEngine(factory);
        this.settings = settings;
    }

    public CloudEngine engine() {
        return engine;
    }

    public void clear() {
        engine.clear();
        boundLevel = null;
    }

    public void render(ClientLevel level, Camera camera, PoseStack poseStack, Matrix4f projection) {
        CloudSettings s = settings.get();
        if (!s.enabled || level == null) {
            if (forcedVanillaOff) {
                mc().options.cloudStatus().set(savedCloudStatus);
                forcedVanillaOff = false;
            }
            return;
        }
        if (s.shaderSupport && ModCompat.isRenderingShadowPass()) {
            return;
        }
        Minecraft mc = mc();

        // Stand aside for OptiFine, or for shaderpack clouds when yielding to shader / volumetric clouds.
        boolean optiFineWins = s.respectOptiFine && OptiFineCompat.detected();
        boolean shaderPackInUse = s.shaderSupport && ModCompat.isShaderPackInUse();
        boolean shaderVolumetricWins = shaderPackInUse && s.yieldToVolumetricShaderClouds
                && ModCompat.isShaderPackDisablingClouds();
        boolean shaderWins = shaderPackInUse && (s.yieldToShaderClouds || shaderVolumetricWins);
        boolean externalCloudsWin = optiFineWins || shaderWins;
        if (!externalCloudsWin && s.forceVanillaCloudsOff) {
            if (mc.options.cloudStatus().get() != CloudStatus.OFF) {
                savedCloudStatus = mc.options.cloudStatus().get();
                mc.options.cloudStatus().set(CloudStatus.OFF);
                forcedVanillaOff = true;
            }
        } else if (forcedVanillaOff) {
            mc.options.cloudStatus().set(savedCloudStatus);
            forcedVanillaOff = false;
        }
        if (externalCloudsWin) {
            return;
        }
        if (s.distantHorizonsSupport) {
            ModCompat.syncDistantHorizonsClouds(s.disableLodModClouds);
        }

        long now = System.nanoTime();
        float dt = lastFrameNanos == 0 ? 0f : Math.min(0.25f, (now - lastFrameNanos) / 1.0E9f);
        lastFrameNanos = now;

        // Re-seed from the world so every world gets its own sky.
        if (boundLevel != level) {
            boundLevel = level;
            engine.clear();
            engine.setSeed(worldSeed(level));
        }

        // Drift north-east-ish; two prime-ish factors avoid visible repetition.
        float wind = dt * s.windSpeed;
        engine.update(wind * 0.83f, wind * 0.55f);

        float effectiveDistance = ModCompat.effectiveCloudDistance(s, 1536f);
        float camXf = (float) camera.getPosition().x;
        float camZf = (float) camera.getPosition().z;
        int camRX = engine.camRegionX(camXf);
        int camRZ = engine.camRegionZ(camZf);
        int radius = Math.max(1, (int) Math.ceil(effectiveDistance / Math.max(1, s.cellSizeXZ) / 8f));
        engine.gc(camRX, camRZ, radius);
        engine.ensure(camRX, camRZ, radius);
        engine.rebuildSome(2); // amortized remeshing: at most two regions per frame

        // Collect visible regions, far-to-near so blending layers correctly.
        List<CloudEngine.Entry> order = new ArrayList<>();
        for (CloudEngine.Entry e : engine.regions()) {
            if (Math.abs(e.rx - camRX) <= radius && Math.abs(e.rz - camRZ) <= radius) {
                order.add(e);
            }
        }
        final float fx = camXf, fz = camZf;
        order.sort(Comparator.comparingDouble((CloudEngine.Entry e) -> {
            float dx = engine.regionWorldX(e.rx) + s.cellSizeXZ * 4f - fx;
            float dz = engine.regionWorldZ(e.rz) + s.cellSizeXZ * 4f - fz;
            return -(dx * dx + dz * dz);
        }));

        float[] tint = tint(level, s);
        float fogEnd = effectiveDistance;
        float fogStart = effectiveDistance * 0.55f;
        boolean shaderActive = s.shaderSupport && ModCompat.isShaderPackInUse();

        poseStack.pushPose();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableCull(); // formations are walk-through: show interiors
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(tint[0], tint[1], tint[2], s.alpha);
        if (!shaderActive) {
            RenderSystem.setShaderFogStart(fogStart);
            RenderSystem.setShaderFogEnd(fogEnd);
        }
        ShaderInstance shader = GameRenderer.getPositionColorShader();
        if (shader != null) {
            for (CloudEngine.Entry e : order) {
                BufferMesh mesh = (BufferMesh) e.mesh;
                if (mesh.isEmpty()) {
                    continue;
                }
                poseStack.pushPose();
                poseStack.translate(engine.regionWorldX(e.rx) - camXf, 0f,
                        engine.regionWorldZ(e.rz) - camZf);
                mesh.draw(poseStack.last(), projection, shader);
                poseStack.popPose();
            }
        }
        RenderSystem.setShaderColor(1f, 1f, 1f, 1f);
        RenderSystem.enableCull();
        RenderSystem.depthMask(true);
        poseStack.popPose();

        if (!shaderActive) {
            restoreFog(mc, level, camera);
        }
    }

    /** Client-visible world seed: real seed in singleplayer, stable fallback on servers. */
    private static long worldSeed(ClientLevel level) {
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null && server.overworld() != null) {
            return server.overworld().getSeed();
        }
        return level.dimension().location().toString().hashCode();
    }

    /** Re-establishes terrain fog for the pipeline stages that follow us. */
    private static void restoreFog(Minecraft mc, ClientLevel level, Camera camera) {
        FogRenderer.setupFog(camera, FogRenderer.FogMode.FOG_TERRAIN,
                mc.options.getEffectiveRenderDistance(),
                level.effects().isFoggyAt(Mth.floor(camera.getPosition().x),
                        Mth.floor(camera.getPosition().z)),
                1.0f);
    }

    private static Minecraft mc() {
        return Minecraft.getInstance();
    }

    /** Day/night blue-shift plus rain/storm darkening. */
    private static float[] tint(ClientLevel level, CloudSettings s) {
        long dayTime = Math.floorMod(level.getDayTime(), 24000L);
        float dayness = 0f;
        if (dayTime < 12000L) {
            float t = dayTime / 12000f;
            dayness = Mth.clamp(Mth.sin((float) Math.PI * t), 0f, 1f);
            dayness = dayness * dayness * (3f - 2f * dayness); // soft dawn/dusk
        }
        float storm = Mth.clamp(level.getRainLevel(1.0f) + level.getThunderLevel(1.0f) * 0.5f, 0f, 1f);
        float darken = 1f - s.rainDarkening * storm;
        float nb = s.nightBrightness;
        float r = ((1f - dayness) * (nb * 0.80f) + dayness) * darken;
        float g = ((1f - dayness) * (nb * 0.87f) + dayness) * darken;
        float b = ((1f - dayness) * (nb * 1.00f) + dayness) * darken;
        return new float[]{r, g, b};
    }
}
