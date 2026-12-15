package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * Render loop for MC 26.3 (Fabric submit path). MC 26.3 has no immediate-mode
 * RenderPass extension point (that arrived with the level API in 26.4), so
 * clouds are pushed through the vanilla submit system instead:
 * submitCustomGeometry with the unlit POSITION_COLOR debug-quads render
 * type — the same pipeline family the 26.4 build drives directly. All the
 * shading (day/night tint, storm darkening, per-quad distance fade) is
 * baked into vertex colors exactly as on 26.4. Original implementation,
 * no mixins.
 */
public final class CloudQuads {

    public interface SettingsSource {
        CloudSettings get();
    }

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;
    private int drawnQuads;

    public CloudQuads(CloudEngine.MeshFactory factory, SettingsSource settings) {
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

    public int drawnQuads() {
        return drawnQuads;
    }

    /**
     * Called from Fabric's COLLECT_SUBMITS hook once per frame. Advances the
     * cloud field and submits one custom-geometry batch of camera-relative,
     * pre-shaded quads.
     *
     * @param ctx   the level submit context (render state + node collector)
     * @param level the client world (rain levels, dimension)
     */
    public void render(LevelRenderContext ctx, ClientLevel level) {
        drawnQuads = 0;
        CloudSettings s = settings.get();
        if (!s.enabled || level == null || ctx == null) {
            if (forcedVanillaOff) {
                mc().options.cloudStatus().set(savedCloudStatus);
                forcedVanillaOff = false;
            }
            return;
        }
        if (s.shaderSupport && ModCompat.isRenderingShadowPass()) {
            return;
        }
        LevelRenderState state = ctx.levelState();
        if (state == null || state.cameraRenderState == null || !state.cameraRenderState.initialized) {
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

        Vec3 cam = state.cameraRenderState.pos;
        if (cam == null) {
            return;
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

        final float effectiveDistance = ModCompat.effectiveCloudDistance(s, 1536f);
        final float camXf = (float) cam.x;
        final float camZf = (float) cam.z;
        final float camYf = (float) cam.y;
        int camRX = engine.camRegionX(camXf);
        int camRZ = engine.camRegionZ(camZf);
        int radius = Math.max(1, (int) Math.ceil(effectiveDistance / Math.max(1, s.cellSizeXZ) / 8f));
        engine.gc(camRX, camRZ, radius);
        engine.ensure(camRX, camRZ, radius);
        engine.rebuildSome(2); // amortized remeshing: at most two regions per frame

        // Collect visible regions, far-to-near so blending layers correctly.
        java.util.List<CloudEngine.Entry> order = new java.util.ArrayList<>();
        for (CloudEngine.Entry e : engine.regions()) {
            if (Math.abs(e.rx - camRX) <= radius && Math.abs(e.rz - camRZ) <= radius
                    && e.mesh != null && !((BufferMesh) e.mesh).isEmpty()) {
                order.add(e);
            }
        }
        final float fx = camXf, fz = camZf;
        order.sort(java.util.Comparator.comparingDouble((CloudEngine.Entry e) -> {
            float dx = engine.regionWorldX(e.rx) + s.cellSizeXZ * 4f - fx;
            float dz = engine.regionWorldZ(e.rz) + s.cellSizeXZ * 4f - fz;
            return -(dx * dx + dz * dz);
        }));
        if (order.isEmpty()) {
            return;
        }

        final float[] tint = tint(level, state, s);
        final CloudSettings cs = s;
        final CloudEngine eng = engine;

        // Per-quad distance fade replaces shader fog; same curve as 26.4.
        final float fogEnd = effectiveDistance;
        final float fogStart = effectiveDistance * 0.55f;
        final float fadeBand = Math.max(1f, fogEnd - fogStart);

        ctx.submitNodeCollector().submitCustomGeometry(
                new PoseStack(), RenderTypes.debugQuads(),
                (pose, vc) -> {
                    int quads = 0;
                    for (CloudEngine.Entry e : order) {
                        BufferMesh mesh = (BufferMesh) e.mesh;
                        float[] src = mesh.data();
                        float offX = eng.regionWorldX(e.rx) - camXf;
                        float offZ = eng.regionWorldZ(e.rz) - camZf;
                        int n = mesh.quadCount();
                        for (int q = 0; q < n; q++) {
                            int o = q * CloudEngine.FLOATS_PER_QUAD;
                            float cx = (src[o] + src[o + 3] + src[o + 6] + src[o + 9]) * 0.25f + offX;
                            float cz = (src[o + 2] + src[o + 5] + src[o + 8] + src[o + 11]) * 0.25f + offZ;
                            float dist = (float) Math.sqrt(cx * cx + cz * cz);
                            float fade = clamp01(1f - (dist - fogStart) / fadeBand);
                            int a = (int) (clamp01(cs.alpha) * fade * 255f);
                            if (a <= 0) {
                                continue;
                            }
                            int shade = (int) (src[o + 12] * 255f) & 0xFF;
                            int cr = (int) (clamp01(tint[0]) * 255f) * shade / 255;
                            int cg = (int) (clamp01(tint[1]) * 255f) * shade / 255;
                            int cb = (int) (clamp01(tint[2]) * 255f) * shade / 255;
                            for (int v = 0; v < 4; v++) {
                                int vo = o + v * 3;
                                vc.addVertex(pose, src[vo] + offX, src[vo + 1] - camYf, src[vo + 2] + offZ)
                                        .setColor(cr, cg, cb, a);
                            }
                            quads++;
                        }
                    }
                    drawnQuads = quads;
                });
    }

    /** Client-visible world seed: real seed in singleplayer, stable fallback on servers. */
    private static long worldSeed(ClientLevel level) {
        IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null && server.overworld() != null) {
            return server.overworld().getSeed();
        }
        return level.dimension().identifier().toString().hashCode();
    }

    private static Minecraft mc() {
        return Minecraft.getInstance();
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /**
     * Day/night blue-shift plus rain/storm darkening. Day light is derived
     * from the sky's own color luminance (phase-safe: works whatever the
     * sunAngle convention of this version is).
     */
    private static float[] tint(ClientLevel level, LevelRenderState state, CloudSettings s) {
        float dayness = 1f;
        Vector3fc sky = state.skyRenderState == null ? null : state.skyRenderState.skyColor;
        if (sky != null) {
            float lum = 0.2126f * sky.x() + 0.7152f * sky.y() + 0.0722f * sky.z();
            dayness = clamp01((lum - 0.06f) / (0.42f - 0.06f));
            dayness = dayness * dayness * (3f - 2f * dayness); // soften dawn/dusk
        }
        float storm = clamp01(level.getRainLevel(1.0f) + level.getThunderLevel(1.0f) * 0.5f);
        float darken = 1f - s.rainDarkening * storm;
        float nb = s.nightBrightness;
        float r = ((1f - dayness) * (nb * 0.80f) + dayness) * darken;
        float g = ((1f - dayness) * (nb * 0.87f) + dayness) * darken;
        float b = ((1f - dayness) * (nb * 1.00f) + dayness) * darken;
        return new float[]{r, g, b};
    }
}
