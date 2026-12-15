package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudMesher;
import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.joml.Vector4fc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Loader-neutral solid + soft-edge render loop for MC 26.x (renderpearl draw path).
 * <p>
 * Frustum-culls cloud tiles, sorts visible tiles near-to-far for Early-Z,
 * shades each vertex from per-lump volumetric lighting + voxel crevice AO
 * through the 3-stop noon palette (#AECBEA shadow -> #DDEBFA mid ->
 * #FFFFFF sunlit) with very weak face-direction shading (&lt; 3% spread), fades
 * distant clouds smoothly into the sky's blue, and renders outer edge puffs
 * at ~70% opacity using a depth pre-pass so inner cube faces never show.
 */
public final class CloudRenderer {

    public interface SettingsSource {
        CloudSettings get();
    }

    /** POSITION_COLOR vertex: 3 packed floats + 4 RGBA bytes. */
    private static final int VERTEX_BYTES = 16;
    private static final int VERTS_PER_QUAD = 4;
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    /** Cardinal normals indexed by CloudMesher.FACE_* (0=+Y, 1=-Y, 2=+X, 3=-X, 4=+Z, 5=-Z). */
    private static final float[] FACE_NX = {0f, 0f, 1f, -1f, 0f, 0f};
    private static final float[] FACE_NY = {1f, -1f, 0f, 0f, 0f, 0f};
    private static final float[] FACE_NZ = {0f, 0f, 0f, 0f, 1f, -1f};

    /** Exact Noon palette: sunlit #FFFFFF, mid #DDEBFA, shadow #AECBEA. */
    private static final float SUNLIT_R = 1.0000f, SUNLIT_G = 1.0000f, SUNLIT_B = 1.0000f;
    private static final float MID_R = 221f / 255f, MID_G = 235f / 255f, MID_B = 250f / 255f;
    private static final float SHADOW_R = 174f / 255f, SHADOW_G = 203f / 255f, SHADOW_B = 234f / 255f;

    /** Conservative view-space frustum tangents used if projection matrix reflection is unavailable. */
    private static final float FALLBACK_HALF_TAN_Y = 1.25f;
    private static final float FALLBACK_HALF_TAN_X = 2.25f;

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;

    /** Three-slot vertex buffer rings for core opaque and edge-puff translucent passes. */
    private final GpuBuffer[] coreVbRing = new GpuBuffer[3];
    private final GpuBuffer[] edgeVbRing = new GpuBuffer[3];
    private int vbIndex;
    private ByteBuffer coreStagingBuffer;
    private ByteBuffer edgeStagingBuffer;
    private int drawnQuads;

    /** Reusable per-frame scratch buffers to avoid render-thread allocations. */
    private final List<CloudEngine.Entry> visibleOrder = new ArrayList<>(256);
    private final float[] stopShadow = new float[3];
    private final float[] stopMid = new float[3];
    private final float[] stopSunlit = new float[3];
    private final float[] dirBias = new float[CloudMesher.FACE_COUNT];
    private final float[] fogRgb = new float[3];
    private final float[] skyRgb = new float[3];
    private final float[] solarDir = new float[3];
    private final Matrix4f clipMatrix = new Matrix4f();

    /** One-time cached reflective probes for optional MC 26.4 fog/projection/weather methods. */
    private static volatile boolean reflectionInit;
    private static Method renderSystemProjectionMethod;
    private static Method renderSystemFogColorMethod;
    private static Field levelFogColorField;
    private static Field skyFogColorField;
    private static volatile boolean weatherReflectionInit;
    private static Method levelRainLevelMethod;
    private static Method levelThunderLevelMethod;

    public CloudRenderer(CloudEngine.MeshFactory factory, SettingsSource settings) {
        this.engine = new CloudEngine(factory, true);
        this.settings = settings;
    }

    public CloudEngine engine() {
        return engine;
    }

    public void clear() {
        engine.clear();
        boundLevel = null;
        releaseRing();
    }

    /**
     * Evaluates whether clouds should draw this frame while keeping vanilla / DH
     * cloud toggles synchronized. Useful before opening a standalone RenderPass.
     */
    public boolean shouldDrawFrame(ClientLevel level) {
        CloudSettings s = settings.get();
        if (!s.enabled || level == null) {
            if (forcedVanillaOff) {
                mc().options.cloudStatus().set(savedCloudStatus);
                forcedVanillaOff = false;
            }
            drawnQuads = 0;
            return false;
        }
        if (s.shaderSupport && ModCompat.isRenderingShadowPass()) {
            drawnQuads = 0;
            return false;
        }
        Minecraft mc = mc();
        boolean optiFineWins = s.respectOptiFine && OptiFineCompat.detected();
        boolean shaderWins = s.shaderSupport && s.yieldToShaderClouds && ModCompat.isShaderPackInUse();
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
            drawnQuads = 0;
            return false;
        }
        if (s.distantHorizonsSupport) {
            ModCompat.syncDistantHorizonsClouds(s.disableLodModClouds);
        }
        return true;
    }

    /**
     * @param pass  the level render pass we are called from (after translucent terrain)
     * @param oit   the pass's OIT stage
     * @param state level render state (camera, sky, weather)
     * @param level the client world (time, dimension)
     */
    public void render(RenderPass pass, OitStage oit, LevelRenderState state, ClientLevel level) {
        if (pass == null || state == null || !shouldDrawFrame(level)) {
            if (pass == null || state == null) {
                drawnQuads = 0;
            }
            return;
        }
        CloudSettings s = settings.get();
        Minecraft mc = mc();

        Vec3 cam = state.cameraRenderState == null ? Vec3.ZERO : state.cameraRenderState.pos;
        if (cam == null) {
            drawnQuads = 0;
            return;
        }

        // Propagate live settings (baseY, cellSizeXZ/Y, layers, density) into the mesher engine.
        engine.syncSettings(s);

        long now = System.nanoTime();
        float dt = lastFrameNanos == 0 ? 0f : Math.min(0.25f, (now - lastFrameNanos) / 1.0E9f);
        lastFrameNanos = now;

        // Re-seed from the world so every world gets its own sky.
        if (boundLevel != level) {
            boundLevel = level;
            engine.clear();
            engine.setSeed(worldSeed(level));
        }

        // Drift smoothly in pattern space (no remeshing needed for drift).
        float wind = dt * s.windSpeed;
        engine.update(wind * 0.83f, wind * 0.55f);

        celestialDirection(level, solarDir);
        engine.updateSunDirection(solarDir[0], solarDir[1], solarDir[2]);

        float effectiveDistance = ModCompat.effectiveCloudDistance(s, 2200f);
        float camXf = (float) cam.x;
        float camYf = (float) cam.y;
        float camZf = (float) cam.z;
        int camRX = engine.camRegionX(camXf);
        int camRZ = engine.camRegionZ(camZf);
        float regionSize = Math.max(1f, engine.regionWorldSize());
        int radius = Math.max(1, (int) Math.ceil(effectiveDistance / regionSize));
        engine.gc(camRX, camRZ, radius);
        engine.ensure(camRX, camRZ, radius);
        engine.rebuildSome(4);

        Matrix4f modelView = RenderSystem.getModelViewMatrixCopy();
        Matrix4fc projection = resolveProjectionMatrix(state);
        boolean hasClipFrustum = false;
        if (projection != null) {
            projection.mul(modelView, clipMatrix);
            hasClipFrustum = true;
        }

        float fogEnd = Math.max(701f, effectiveDistance);
        float fogStart = Math.min(700f, fogEnd * 0.45f);
        float fogEndSq = fogEnd * fogEnd;
        float fogStartSq = fogStart * fogStart;
        float fadeBand = Math.max(1f, fogEnd - fogStart);
        float minCloudY = s.baseY - camYf;
        float maxCloudY = s.baseY + CloudMesher.MAX_CLOUD_HEIGHT - camYf;

        // Collect frustum-visible and in-range tiles.
        visibleOrder.clear();
        for (CloudEngine.Entry e : engine.regions()) {
            if (Math.abs(e.rx - camRX) > radius || Math.abs(e.rz - camRZ) > radius) {
                continue;
            }
            BufferMesh mesh = (BufferMesh) e.mesh;
            if (mesh == null || mesh.isEmpty()) {
                continue;
            }
            float minX = engine.regionWorldX(e.rx) - camXf;
            float minZ = engine.regionWorldZ(e.rz) - camZf;
            float maxX = minX + regionSize;
            float maxZ = minZ + regionSize;

            // Circular distance cull against the closest XZ point on the tile.
            float nearX = clamp(0f, minX, maxX);
            float nearZ = clamp(0f, minZ, maxZ);
            if (nearX * nearX + nearZ * nearZ >= fogEndSq) {
                continue;
            }

            // Frustum cull the tile AABB in camera-relative space.
            if (!isTileVisible(minX, minCloudY, minZ, maxX, maxCloudY, maxZ,
                    modelView, hasClipFrustum ? clipMatrix : null)) {
                continue;
            }
            visibleOrder.add(e);
        }

        if (visibleOrder.isEmpty()) {
            drawnQuads = 0;
            return;
        }

        // Sort near-to-far so opaque core Early-Z rejects occluded tiles cleanly.
        float halfRegion = regionSize * 0.5f;
        visibleOrder.sort(Comparator.comparingDouble((CloudEngine.Entry e) -> {
            float dx = engine.regionWorldX(e.rx) + halfRegion - camXf;
            float dz = engine.regionWorldZ(e.rz) + halfRegion - camZf;
            return dx * dx + dz * dz;
        }));

        int totalQuads = 0;
        for (CloudEngine.Entry e : visibleOrder) {
            totalQuads += ((BufferMesh) e.mesh).quadCount();
        }
        int requiredBytes = totalQuads * VERTS_PER_QUAD * VERTEX_BYTES;
        ByteBuffer coreBytes = acquireCoreStagingBuffer(requiredBytes);
        ByteBuffer edgeBytes = acquireEdgeStagingBuffer(Math.max(16 * 1024, requiredBytes / 3));
        coreBytes.clear();
        edgeBytes.clear();

        float daylight = smoothstep(-0.22f, 0.04f, solarDir[1]);
        float sunset = clamp01(1f - Math.abs(solarDir[1]) / 0.24f) * smoothstep(-0.20f, 0.01f, solarDir[1]);
        float nightBrightness = clamp01(s.nightBrightness);
        float rain = resolveRainLevel(level);
        float rainDarkening = clamp01(s.rainDarkening);

        resolveSkyAndFogColors(state, daylight, sunset, skyRgb, fogRgb);
        precomputePaletteStops(solarDir, daylight, sunset, nightBrightness, rain, rainDarkening);

        float fogR = fogRgb[0];
        float fogG = fogRgb[1];
        float fogB = fogRgb[2];

        for (CloudEngine.Entry e : visibleOrder) {
            BufferMesh mesh = (BufferMesh) e.mesh;
            float[] src = mesh.data();
            float offX = engine.regionWorldX(e.rx) - camXf;
            float offZ = engine.regionWorldZ(e.rz) - camZf;

            float farX = Math.max(Math.abs(offX), Math.abs(offX + regionSize));
            float farY = Math.max(Math.abs(minCloudY), Math.abs(maxCloudY));
            float farZ = Math.max(Math.abs(offZ), Math.abs(offZ + regionSize));
            boolean needsFog = (farX * farX + farY * farY + farZ * farZ) > fogStartSq;

            int quads = mesh.quadCount();
            for (int q = 0; q < quads; q++) {
                int o = q * CloudEngine.VOLUME_FLOATS_PER_QUAD;
                float vx0 = src[o] + offX, vy0 = src[o + 1] - camYf, vz0 = src[o + 2] + offZ;
                float vx1 = src[o + 3] + offX, vy1 = src[o + 4] - camYf, vz1 = src[o + 5] + offZ;
                float vx2 = src[o + 6] + offX, vy2 = src[o + 7] - camYf, vz2 = src[o + 8] + offZ;
                float vx3 = src[o + 9] + offX, vy3 = src[o + 10] - camYf, vz3 = src[o + 11] + offZ;

                float d0Sq = vx0 * vx0 + vy0 * vy0 + vz0 * vz0;
                float d1Sq = vx1 * vx1 + vy1 * vy1 + vz1 * vz1;
                float d2Sq = vx2 * vx2 + vy2 * vy2 + vz2 * vz2;
                float d3Sq = vx3 * vx3 + vy3 * vy3 + vz3 * vz3;
                if (needsFog && d0Sq >= fogEndSq && d1Sq >= fogEndSq && d2Sq >= fogEndSq && d3Sq >= fogEndSq) {
                    continue;
                }

                int faceDir = clampFaceDir(src[o + 12]);
                float bias = dirBias[faceDir];
                float opacity = clamp01(src[o + 13]);
                boolean isEdge = opacity < 0.99f;
                ByteBuffer dst = isEdge ? edgeBytes : coreBytes;

                putLitVertex(dst, vx0, vy0, vz0, src[o + 14], bias, opacity, isEdge, needsFog, d0Sq, fogStart, fadeBand, fogR, fogG, fogB);
                putLitVertex(dst, vx1, vy1, vz1, src[o + 15], bias, opacity, isEdge, needsFog, d1Sq, fogStart, fadeBand, fogR, fogG, fogB);
                putLitVertex(dst, vx2, vy2, vz2, src[o + 16], bias, opacity, isEdge, needsFog, d2Sq, fogStart, fadeBand, fogR, fogG, fogB);
                putLitVertex(dst, vx3, vy3, vz3, src[o + 17], bias, opacity, isEdge, needsFog, d3Sq, fogStart, fadeBand, fogR, fogG, fogB);
            }
        }

        coreBytes.flip();
        edgeBytes.flip();
        int coreQuads = (coreBytes.remaining() / VERTEX_BYTES) / VERTS_PER_QUAD;
        int edgeQuads = (edgeBytes.remaining() / VERTEX_BYTES) / VERTS_PER_QUAD;
        if (coreQuads <= 0 && edgeQuads <= 0) {
            drawnQuads = 0;
            return;
        }

        var transform = RenderSystem.getDynamicUniforms().writeTransform(modelView);
        int maxQuads = Math.max(coreQuads, edgeQuads);
        var seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        seq.requestIndexCount(maxQuads * 6);
        GpuBuffer indexBuffer = seq.getBuffer();

        int slot = vbIndex;
        vbIndex = (vbIndex + 1) % coreVbRing.length;
        drawnQuads = coreQuads + edgeQuads;

        // Pass 1: Opaque main cloud body (with vanilla fallback when shader mods block custom pipelines).
        if (coreQuads > 0) {
            var compiledCore = RenderSystem.getCompiledPipelineNullable(CloudOpaquePipeline.core(), pass.activeSubpass());
            if (compiledCore == null && s.shaderSupport) {
                compiledCore = RenderSystem.getCompiledPipelineNullable(
                        CloudOpaquePipeline.vanillaFallback(oit), pass.activeSubpass());
            }
            if (compiledCore != null) {
                GpuBuffer oldCore = coreVbRing[slot];
                GpuBuffer coreVb = RenderSystem.getDevice().createBuffer(
                        () -> "PixlSky core vertices", GpuBuffer.USAGE_VERTEX, coreBytes);
                coreVbRing[slot] = coreVb;
                if (oldCore != null) {
                    oldCore.close();
                }
                pass.setPipeline(compiledCore);
                pass.setUniform("DynamicTransforms", transform);
                pass.setIndexBuffer(indexBuffer, seq.type());
                pass.setVertexBuffer(0, coreVb.slice());
                pass.drawIndexed(coreQuads * 6, 1, 0, 0, 0);
            }
        }

        // Pass 2 & 3: Outer edge puffs (~70% opacity) with depth pre-pass so inner faces never show.
        if (edgeQuads > 0) {
            var compiledEdgeDepth = RenderSystem.getCompiledPipelineNullable(
                    CloudOpaquePipeline.edgeDepthPrepass(), pass.activeSubpass());
            var compiledEdgeColor = RenderSystem.getCompiledPipelineNullable(
                    CloudOpaquePipeline.edgeTranslucent(), pass.activeSubpass());
            boolean usingFallback = false;
            if ((compiledEdgeDepth == null || compiledEdgeColor == null) && s.shaderSupport) {
                compiledEdgeColor = RenderSystem.getCompiledPipelineNullable(
                        CloudOpaquePipeline.vanillaFallback(oit), pass.activeSubpass());
                usingFallback = compiledEdgeColor != null;
            }
            if (usingFallback || (compiledEdgeDepth != null && compiledEdgeColor != null)) {
                GpuBuffer oldEdge = edgeVbRing[slot];
                GpuBuffer edgeVb = RenderSystem.getDevice().createBuffer(
                        () -> "PixlSky edge vertices", GpuBuffer.USAGE_VERTEX, edgeBytes);
                edgeVbRing[slot] = edgeVb;
                if (oldEdge != null) {
                    oldEdge.close();
                }
                int edgeIndices = edgeQuads * 6;
                var edgeSlice = edgeVb.slice();

                if (!usingFallback) {
                    pass.setPipeline(compiledEdgeDepth);
                    pass.setUniform("DynamicTransforms", transform);
                    pass.setIndexBuffer(indexBuffer, seq.type());
                    pass.setVertexBuffer(0, edgeSlice);
                    pass.drawIndexed(edgeIndices, 1, 0, 0, 0);
                }

                pass.setPipeline(compiledEdgeColor);
                pass.setUniform("DynamicTransforms", transform);
                pass.setIndexBuffer(indexBuffer, seq.type());
                pass.setVertexBuffer(0, edgeSlice);
                pass.drawIndexed(edgeIndices, 1, 0, 0, 0);
            }
        }
    }

    public int drawnQuads() {
        return drawnQuads;
    }

    private ByteBuffer acquireCoreStagingBuffer(int requiredBytes) {
        if (coreStagingBuffer == null || coreStagingBuffer.capacity() < requiredBytes) {
            int alloc = Math.max(requiredBytes, 256 * 1024);
            coreStagingBuffer = ByteBuffer.allocateDirect(alloc).order(ByteOrder.nativeOrder());
        }
        return coreStagingBuffer;
    }

    private ByteBuffer acquireEdgeStagingBuffer(int requiredBytes) {
        if (edgeStagingBuffer == null || edgeStagingBuffer.capacity() < requiredBytes) {
            int alloc = Math.max(requiredBytes, 64 * 1024);
            edgeStagingBuffer = ByteBuffer.allocateDirect(alloc).order(ByteOrder.nativeOrder());
        }
        return edgeStagingBuffer;
    }

    private void releaseRing() {
        for (int i = 0; i < coreVbRing.length; i++) {
            if (coreVbRing[i] != null) {
                coreVbRing[i].close();
                coreVbRing[i] = null;
            }
            if (edgeVbRing[i] != null) {
                edgeVbRing[i].close();
                edgeVbRing[i] = null;
            }
        }
    }

    /**
     * Precomputes the 3-stop cloud color gradient (shadow -> mid -> sunlit) and weak
     * face-direction shading multipliers (&lt; 3% spread, strictly under 8%).
     * Clear noon targets: sunlit #FFFFFF, mid #DDEBFA, shadow #AECBEA.
     */
    private void precomputePaletteStops(float[] solar, float daylight, float sunset,
                                        float nightBrightness, float rain, float rainDarkening) {
        // Exact cloud_reference.py lighting: all face shading differences come from lit and bottom *= 0.75.
        for (int f = 0; f < CloudMesher.FACE_COUNT; f++) {
            dirBias[f] = 1.0f;
        }

        float rainMul = rain > 0.01f ? (1f - rainDarkening * 0.65f * rain) : 1f;
        float stormDesat = rain > 0.01f ? (0.40f * rain) : 0f;
        float nightScale = clamp(nightBrightness / 0.30f, 0.25f, 1.6f);

        computeStop(stopShadow, SHADOW_R, SHADOW_G, SHADOW_B,
                0.553f, 0.600f, 0.796f,
                0.098f * nightScale, 0.125f * nightScale, 0.184f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul);
        computeStop(stopMid, MID_R, MID_G, MID_B,
                0.780f, 0.804f, 0.910f,
                0.176f * nightScale, 0.216f * nightScale, 0.298f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul);
        computeStop(stopSunlit, SUNLIT_R, SUNLIT_G, SUNLIT_B,
                1.000f, 0.851f, 0.675f,
                0.360f * nightScale, 0.416f * nightScale, 0.545f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul);
    }

    private static void computeStop(float[] out, float dayR, float dayG, float dayB,
                                    float sunSetR, float sunSetG, float sunSetB,
                                    float nightR, float nightG, float nightB,
                                    float daylight, float sunset,
                                    float rain, float stormDesat, float rainMul) {
        float r = dayR;
        float g = dayG;
        float b = dayB;
        if (sunset > 0.001f) {
            float mix = sunset * 0.84f;
            r = lerp(r, sunSetR, mix);
            g = lerp(g, sunSetG, mix);
            b = lerp(b, sunSetB, mix);
        }
        r = lerp(nightR, r, daylight);
        g = lerp(nightG, g, daylight);
        b = lerp(nightB, b, daylight);

        if (rain > 0.01f) {
            float lum = r * 0.30f + g * 0.59f + b * 0.11f;
            r = lerp(r, lum * 0.94f, stormDesat) * rainMul;
            g = lerp(g, lum * 0.97f, stormDesat) * rainMul;
            b = lerp(b, lum * 1.03f, stormDesat) * rainMul;
        }
        out[0] = clamp01(r);
        out[1] = clamp01(g);
        out[2] = clamp01(b);
    }

    private void putLitVertex(ByteBuffer bytes, float vx, float vy, float vz,
                              float light, float dirMul, float opacity, boolean isEdge,
                              boolean needsFog, float distSq, float fogStart, float fadeBand,
                              float fogR, float fogG, float fogB) {
        float l = clamp01(light);
        float cr, cg, cb;
        if (l <= 0.5f) {
            float t = l * 2f;
            cr = lerp(stopShadow[0], stopMid[0], t) * dirMul;
            cg = lerp(stopShadow[1], stopMid[1], t) * dirMul;
            cb = lerp(stopShadow[2], stopMid[2], t) * dirMul;
        } else {
            float t = (l - 0.5f) * 2f;
            cr = lerp(stopMid[0], stopSunlit[0], t) * dirMul;
            cg = lerp(stopMid[1], stopSunlit[1], t) * dirMul;
            cb = lerp(stopMid[2], stopSunlit[2], t) * dirMul;
        }
        float alpha = isEdge ? opacity : 1.0f;
        if (needsFog) {
            float dist = (float) Math.sqrt(distSq);
            float fogFactor = clamp01((dist - fogStart) / fadeBand);
            cr = cr + (fogR - cr) * fogFactor;
            cg = cg + (fogG - cg) * fogFactor;
            cb = cb + (fogB - cb) * fogFactor;
            if (isEdge) {
                alpha = opacity * (1f - fogFactor * 0.92f);
            }
        }
        bytes.putFloat(vx);
        bytes.putFloat(vy);
        bytes.putFloat(vz);
        bytes.putInt(packRgba(cr, cg, cb, alpha));
    }

    private static int clampFaceDir(float v) {
        int f = (int) (v + 0.5f);
        if (f < 0) return 0;
        if (f >= CloudMesher.FACE_COUNT) return CloudMesher.FACE_COUNT - 1;
        return f;
    }

    private static int packRgba(float r, float g, float b, float a) {
        int ir = (int) (clamp01(r) * 255f + 0.5f);
        int ig = (int) (clamp01(g) * 255f + 0.5f);
        int ib = (int) (clamp01(b) * 255f + 0.5f);
        int ia = (int) (clamp01(a) * 255f + 0.5f);
        if (LITTLE_ENDIAN) {
            return (ia << 24) | (ib << 16) | (ig << 8) | ir;
        }
        return (ir << 24) | (ig << 16) | (ib << 8) | ia;
    }

    /**
     * Frustum-culls a camera-relative tile AABB. Uses exact clip-space side/top/bottom
     * planes when the projection matrix is available, combined with a view-space
     * behind-camera check (reverse-Z safe), or falls back to a conservative 5-plane
     * view-space frustum directly from the model-view matrix.
     */
    private static boolean isTileVisible(float minX, float minY, float minZ,
                                         float maxX, float maxY, float maxZ,
                                         Matrix4f mv, Matrix4f clip) {
        float m02 = mv.m02(), m12 = mv.m12(), m22 = mv.m22(), m32 = mv.m32();
        float minVz = (m02 >= 0f ? m02 * minX : m02 * maxX)
                + (m12 >= 0f ? m12 * minY : m12 * maxY)
                + (m22 >= 0f ? m22 * minZ : m22 * maxZ)
                + m32;
        if (minVz > 1f) {
            return false;
        }

        if (clip != null) {
            if (isOutsidePlane(clip.m03() + clip.m00(), clip.m13() + clip.m10(),
                    clip.m23() + clip.m20(), clip.m33() + clip.m30(),
                    minX, minY, minZ, maxX, maxY, maxZ)) {
                return false;
            }
            if (isOutsidePlane(clip.m03() - clip.m00(), clip.m13() - clip.m10(),
                    clip.m23() - clip.m20(), clip.m33() - clip.m30(),
                    minX, minY, minZ, maxX, maxY, maxZ)) {
                return false;
            }
            if (isOutsidePlane(clip.m03() + clip.m01(), clip.m13() + clip.m11(),
                    clip.m23() + clip.m21(), clip.m33() + clip.m31(),
                    minX, minY, minZ, maxX, maxY, maxZ)) {
                return false;
            }
            if (isOutsidePlane(clip.m03() - clip.m01(), clip.m13() - clip.m11(),
                    clip.m23() - clip.m21(), clip.m33() - clip.m31(),
                    minX, minY, minZ, maxX, maxY, maxZ)) {
                return false;
            }
            return true;
        }

        float m00 = mv.m00(), m10 = mv.m10(), m20 = mv.m20(), m30 = mv.m30();
        float m01 = mv.m01(), m11 = mv.m11(), m21 = mv.m21(), m31 = mv.m31();

        if (isOutsidePlane(m00 - m02 * FALLBACK_HALF_TAN_X, m10 - m12 * FALLBACK_HALF_TAN_X,
                m20 - m22 * FALLBACK_HALF_TAN_X, m30 - m32 * FALLBACK_HALF_TAN_X,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (isOutsidePlane(-m00 - m02 * FALLBACK_HALF_TAN_X, -m10 - m12 * FALLBACK_HALF_TAN_X,
                -m20 - m22 * FALLBACK_HALF_TAN_X, -m30 - m32 * FALLBACK_HALF_TAN_X,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (isOutsidePlane(m01 - m02 * FALLBACK_HALF_TAN_Y, m11 - m12 * FALLBACK_HALF_TAN_Y,
                m21 - m22 * FALLBACK_HALF_TAN_Y, m31 - m32 * FALLBACK_HALF_TAN_Y,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        if (isOutsidePlane(-m01 - m02 * FALLBACK_HALF_TAN_Y, -m11 - m12 * FALLBACK_HALF_TAN_Y,
                -m21 - m22 * FALLBACK_HALF_TAN_Y, -m31 - m32 * FALLBACK_HALF_TAN_Y,
                minX, minY, minZ, maxX, maxY, maxZ)) {
            return false;
        }
        return true;
    }

    private static boolean isOutsidePlane(float a, float b, float c, float d,
                                          float minX, float minY, float minZ,
                                          float maxX, float maxY, float maxZ) {
        float px = a >= 0f ? maxX : minX;
        float py = b >= 0f ? maxY : minY;
        float pz = c >= 0f ? maxZ : minZ;
        return a * px + b * py + c * pz + d < 0f;
    }

    /**
     * Reads live rain/thunder strength from ClientLevel via cached reflection so
     * MC 26.4 compiles cleanly regardless of weather method signatures. Returns 0
     * in clear weather.
     */
    private static float resolveRainLevel(ClientLevel level) {
        if (!weatherReflectionInit) {
            weatherReflectionInit = true;
            try {
                levelRainLevelMethod = findFloatWeatherMethod(level.getClass(), "getRainLevel");
                levelThunderLevelMethod = findFloatWeatherMethod(level.getClass(), "getThunderLevel");
            } catch (Throwable ignored) {
                levelRainLevelMethod = null;
                levelThunderLevelMethod = null;
            }
        }
        float rain = 0f;
        try {
            if (levelRainLevelMethod != null) {
                Object v = levelRainLevelMethod.invoke(level, 1.0f);
                if (v instanceof Number num) {
                    rain = Math.max(rain, clamp01(num.floatValue()));
                }
            }
            if (levelThunderLevelMethod != null) {
                Object v = levelThunderLevelMethod.invoke(level, 1.0f);
                if (v instanceof Number num) {
                    rain = Math.max(rain, clamp01(num.floatValue()));
                }
            }
        } catch (Throwable ignored) {
            return 0f;
        }
        return rain;
    }

    private static Method findFloatWeatherMethod(Class<?> type, String name) {
        for (Method m : type.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == float.class) {
                return m;
            }
        }
        return null;
    }

    /**
     * Resolves both the ambient sky colour and the horizon fog colour.
     * Never allows daytime clouds to fade to black even if skyRenderState.skyColor
     * is dark or uninitialized in a given render pass.
     */
    private static void resolveSkyAndFogColors(LevelRenderState state, float daylight, float sunset,
                                               float[] outSky, float[] outFog) {
        ensureReflectionInit(state);

        float fallbackSkyR = lerp(0.05f, lerp(0.47f, 0.72f, sunset), daylight);
        float fallbackSkyG = lerp(0.07f, lerp(0.66f, 0.50f, sunset), daylight);
        float fallbackSkyB = lerp(0.14f, lerp(1.00f, 0.44f, sunset), daylight);

        float fallbackHorizonR = lerp(0.05f, lerp(0.78f, 0.88f, sunset), daylight);
        float fallbackHorizonG = lerp(0.07f, lerp(0.87f, 0.62f, sunset), daylight);
        float fallbackHorizonB = lerp(0.13f, lerp(1.00f, 0.48f, sunset), daylight);

        boolean hasSky = false;
        Vector3fc sky = state.skyRenderState == null ? null : state.skyRenderState.skyColor;
        if (sky != null) {
            float sx = clamp01(sky.x());
            float sy = clamp01(sky.y());
            float sz = clamp01(sky.z());
            if (sx + sy + sz > 0.02f || daylight <= 0.05f) {
                outSky[0] = sx;
                outSky[1] = sy;
                outSky[2] = sz;
                hasSky = true;
            }
        }
        if (!hasSky) {
            outSky[0] = fallbackSkyR;
            outSky[1] = fallbackSkyG;
            outSky[2] = fallbackSkyB;
        }

        if (tryReadLiveFogColor(state, outFog) && (outFog[0] + outFog[1] + outFog[2] > 0.02f || daylight <= 0.05f)) {
            if (hasSky && daylight > 0.35f) {
                // Blend distant clouds directly to sky colour (cloud_reference.py fog).
                outFog[0] = clamp01(lerp(outFog[0], outSky[0], 0.85f));
                outFog[1] = clamp01(lerp(outFog[1], outSky[1], 0.85f));
                outFog[2] = clamp01(lerp(outFog[2], outSky[2], 0.85f));
            }
            return;
        }

        if (hasSky) {
            outFog[0] = outSky[0];
            outFog[1] = outSky[1];
            outFog[2] = outSky[2];
        } else {
            outFog[0] = fallbackHorizonR;
            outFog[1] = fallbackHorizonG;
            outFog[2] = fallbackHorizonB;
        }
    }

    private static boolean tryReadLiveFogColor(LevelRenderState state, float[] out) {
        try {
            if (levelFogColorField != null && extractColor(levelFogColorField.get(state), out)) {
                return true;
            }
            if (skyFogColorField != null && state.skyRenderState != null
                    && extractColor(skyFogColorField.get(state.skyRenderState), out)) {
                return true;
            }
            if (renderSystemFogColorMethod != null
                    && extractColor(renderSystemFogColorMethod.invoke(null), out)) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall back cleanly to skyColor / horizon haze.
        }
        return false;
    }

    private static boolean extractColor(Object value, float[] out) {
        if (value == null) {
            return false;
        }
        if (value instanceof Vector4fc v) {
            out[0] = clamp01(v.x());
            out[1] = clamp01(v.y());
            out[2] = clamp01(v.z());
            return true;
        }
        if (value instanceof Vector3fc v) {
            out[0] = clamp01(v.x());
            out[1] = clamp01(v.y());
            out[2] = clamp01(v.z());
            return true;
        }
        if (value instanceof float[] arr && arr.length >= 3) {
            out[0] = clamp01(arr[0]);
            out[1] = clamp01(arr[1]);
            out[2] = clamp01(arr[2]);
            return true;
        }
        if (value instanceof Integer argb) {
            int c = argb;
            out[0] = ((c >> 16) & 0xFF) / 255f;
            out[1] = ((c >> 8) & 0xFF) / 255f;
            out[2] = (c & 0xFF) / 255f;
            return true;
        }
        return false;
    }

    private static Matrix4fc resolveProjectionMatrix(LevelRenderState state) {
        if (state != null && state.cameraRenderState != null && state.cameraRenderState.projectionMatrix != null) {
            return state.cameraRenderState.projectionMatrix;
        }
        ensureReflectionInit(state);
        if (renderSystemProjectionMethod != null) {
            try {
                Object result = renderSystemProjectionMethod.invoke(null);
                if (result instanceof Matrix4fc m) {
                    return m;
                }
            } catch (Throwable ignored) {
                renderSystemProjectionMethod = null;
            }
        }
        return null;
    }

    private static void ensureReflectionInit(LevelRenderState state) {
        if (reflectionInit) {
            return;
        }
        reflectionInit = true;
        try {
            for (Method m : RenderSystem.class.getMethods()) {
                if (m.getParameterCount() == 0) {
                    String name = m.getName();
                    if ((name.equals("getProjectionMatrix") || name.equals("getProjectionMatrixCopy"))
                            && Matrix4fc.class.isAssignableFrom(m.getReturnType())) {
                        renderSystemProjectionMethod = m;
                    } else if (name.equals("getShaderFogColor")) {
                        renderSystemFogColorMethod = m;
                    }
                }
            }
            if (state != null) {
                levelFogColorField = findColorField(state.getClass());
                if (state.skyRenderState != null) {
                    skyFogColorField = findColorField(state.skyRenderState.getClass());
                }
            }
        } catch (Throwable ignored) {
            // Optional probes only; compile-safe fallbacks are always active.
        }
    }

    private static Field findColorField(Class<?> type) {
        for (Field f : type.getFields()) {
            String n = f.getName();
            if (n.equals("fogColor") || n.equals("skyFogColor") || n.equals("horizonColor")) {
                return f;
            }
        }
        return null;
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

    private static int floor(float value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : Math.min(max, v);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float smoothstep(float edge0, float edge1, float value) {
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static void celestialDirection(ClientLevel level, float[] out) {
        float phase = (Math.floorMod(level.getOverworldClockTime(), 24000L) / 24000f)
                * (float) (Math.PI * 2.0);
        out[0] = (float) Math.cos(phase);
        out[1] = (float) Math.sin(phase);
        out[2] = 0f;
    }
}
