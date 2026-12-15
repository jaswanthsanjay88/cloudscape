package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudMesher;
import com.cloudscape.common.CloudSettings;
import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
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
 * Caches baked GPU vertex buffers per cloud tile inside {@link BufferMesh}, updating
 * a tile's GPU buffer only when its background mesh rebuilds, time-of-day/rain lighting
 * shifts, or a distant fog-band tile moves noticeably. Steady-state wind drift and camera
 * motion translate cached tiles via per-tile transform uniforms with zero per-frame CPU
 * remeshing or GPU buffer re-allocation.
 * <p>
 * When an Iris / Oculus shader pack is active and not rendering its own volumetric clouds,
 * vertices include packed {@code Normal} attributes matching {@code IrisVertexFormats.CLOUDS}
 * and bind through {@code gbuffers_clouds}.
 */
public final class CloudRenderer {

    public interface SettingsSource {
        CloudSettings get();
    }

    /** Vanilla POSITION_COLOR vertex: 3 floats + 4 RGBA bytes = 16 bytes. */
    private static final int VANILLA_VERTEX_BYTES = 16;
    /** Iris CLOUDS vertex: 3 floats + 4 RGBA bytes + 4 signed normal bytes = 20 bytes. */
    private static final int SHADER_VERTEX_BYTES = 20;
    private static final int VERTS_PER_QUAD = 4;
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    /** Cardinal normals indexed by CloudMesher.FACE_* (0=+Y, 1=-Y, 2=+X, 3=-X, 4=+Z, 5=-Z). */
    private static final float[] FACE_NX = {0f, 0f, 1f, -1f, 0f, 0f};
    private static final float[] FACE_NY = {1f, -1f, 0f, 0f, 0f, 0f};
    private static final float[] FACE_NZ = {0f, 0f, 0f, 0f, 1f, -1f};
    private static final int[] PACKED_FACE_NORMALS = new int[CloudMesher.FACE_COUNT];

    static {
        for (int f = 0; f < CloudMesher.FACE_COUNT; f++) {
            PACKED_FACE_NORMALS[f] = packNormal(FACE_NX[f], FACE_NY[f], FACE_NZ[f]);
        }
    }

    /** Controlled Noon palette (capped under 1.0 to avoid overexposure/bloom clipping). */
    private static final float SUNLIT_R = 0.945f, SUNLIT_G = 0.953f, SUNLIT_B = 0.969f;
    private static final float MID_R = 210f / 255f, MID_G = 226f / 255f, MID_B = 244f / 255f;
    private static final float SHADOW_R = 166f / 255f, SHADOW_G = 194f / 255f, SHADOW_B = 228f / 255f;

    /** Conservative view-space frustum tangents used if projection matrix reflection is unavailable. */
    private static final float FALLBACK_HALF_TAN_Y = 1.25f;
    private static final float FALLBACK_HALF_TAN_X = 2.25f;

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;

    private ByteBuffer coreStagingBuffer;
    private ByteBuffer edgeStagingBuffer;
    private int drawnQuads;

    /** Reusable per-frame scratch buffers to avoid render-thread allocations. */
    private final List<CloudEngine.Entry> visibleOrder = new ArrayList<>(256);
    private final List<GpuBufferSlice> visibleTransforms = new ArrayList<>(256);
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
            drawnQuads = 0;
            return false;
        }
        if (s.distantHorizonsSupport) {
            ModCompat.syncDistantHorizonsClouds(s.disableLodModClouds);
        }
        return true;
    }

    /**
     * @param pass  the level render pass we are called from (after translucent terrain / after main pass)
     * @param oit   the pass's OIT stage
     * @param state level render state (camera, sky, weather)
     * @param level the client world (time, dimension)
     */
    public void render(RenderPass pass, OitStage oit, LevelRenderState state, ClientLevel level) {
        render(pass, oit, state, level, false);
    }

    /**
     * @param pass         the level render pass we are called from
     * @param oit          the pass's OIT stage (null outside OIT)
     * @param state        level render state (camera, sky, weather)
     * @param level        the client world (time, dimension)
     * @param postIrisPass true when rendering after Iris finalizes its post-processing pass
     */
    public void render(RenderPass pass, OitStage oit, LevelRenderState state, ClientLevel level, boolean postIrisPass) {
        if (pass == null || state == null || !shouldDrawFrame(level)) {
            if (pass == null || state == null) {
                drawnQuads = 0;
            }
            return;
        }
        CloudSettings s = settings.get();
        Vec3 cam = state.cameraRenderState == null ? Vec3.ZERO : state.cameraRenderState.pos;
        if (cam == null) {
            drawnQuads = 0;
            return;
        }

        // Propagate live settings (baseY, cellSizeXZ/Y, layers, density, cloudQuality) into engine.
        engine.syncSettings(s);

        long now = System.nanoTime();
        float dt = lastFrameNanos == 0 ? 0f : Math.min(0.25f, (now - lastFrameNanos) / 1.0E9f);
        lastFrameNanos = now;

        if (boundLevel != level) {
            boundLevel = level;
            engine.clear();
            engine.setSeed(worldSeed(level));
        }

        // Drift smoothly via uniform translation offset with zero remeshing overhead.
        float wind = dt * s.windSpeed;
        engine.update(wind * 0.83f, wind * 0.55f);

        celestialDirection(state, level, solarDir);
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

        Matrix4f modelView = (state.cameraRenderState != null && state.cameraRenderState.viewRotationMatrix != null)
                ? new Matrix4f(state.cameraRenderState.viewRotationMatrix)
                : RenderSystem.getModelViewMatrixCopy();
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

            float nearX = clamp(0f, minX, maxX);
            float nearZ = clamp(0f, minZ, maxZ);
            if (nearX * nearX + nearZ * nearZ >= fogEndSq) {
                continue;
            }

            if (!isTileVisible(minX - 8f, minCloudY - 8f, minZ - 8f, maxX + 8f, maxCloudY + 8f, maxZ + 8f,
                    modelView, hasClipFrustum ? clipMatrix : null)) {
                continue;
            }
            visibleOrder.add(e);
        }

        if (visibleOrder.isEmpty()) {
            drawnQuads = 0;
            return;
        }

        // Near-to-far order for Early-Z core & edge depth pre-pass.
        float halfRegion = regionSize * 0.5f;
        visibleOrder.sort(Comparator.comparingDouble((CloudEngine.Entry e) -> {
            float dx = engine.regionWorldX(e.rx) + halfRegion - camXf;
            float dz = engine.regionWorldZ(e.rz) + halfRegion - camZf;
            return dx * dx + dz * dz;
        }));

        boolean useShaderClouds = !postIrisPass && s.shaderSupport && ModCompat.isShaderPackInUse()
                && CloudOpaquePipeline.hasShaderCloudsFormat();

        var subpass = pass.activeSubpass();
        RenderPipeline corePipe = postIrisPass
                ? CloudOpaquePipeline.postCore()
                : (useShaderClouds ? CloudOpaquePipeline.shaderCore() : CloudOpaquePipeline.core());
        RenderPipeline edgeDepthPipe = postIrisPass
                ? CloudOpaquePipeline.postEdgeDepthPrepass()
                : (useShaderClouds ? CloudOpaquePipeline.shaderEdgeDepthPrepass() : CloudOpaquePipeline.edgeDepthPrepass());
        RenderPipeline edgeColorPipe = postIrisPass
                ? CloudOpaquePipeline.postEdgeTranslucent()
                : (useShaderClouds ? CloudOpaquePipeline.shaderEdgeTranslucent() : CloudOpaquePipeline.edgeTranslucent());

        CompiledRenderPipeline compiledCore = RenderSystem.getCompiledPipelineNullable(corePipe, subpass);
        if (compiledCore == null && s.shaderSupport) {
            compiledCore = RenderSystem.getCompiledPipelineNullable(
                    CloudOpaquePipeline.vanillaFallback(oit), subpass);
            useShaderClouds = false;
        }
        CompiledRenderPipeline compiledEdgeDepth = RenderSystem.getCompiledPipelineNullable(edgeDepthPipe, subpass);
        CompiledRenderPipeline compiledEdgeColor = RenderSystem.getCompiledPipelineNullable(edgeColorPipe, subpass);
        boolean edgeFallback = false;
        if ((compiledEdgeDepth == null || compiledEdgeColor == null) && s.shaderSupport) {
            compiledEdgeColor = RenderSystem.getCompiledPipelineNullable(
                    CloudOpaquePipeline.vanillaFallback(oit), subpass);
            edgeFallback = compiledEdgeColor != null;
            if (edgeFallback) {
                useShaderClouds = false;
            }
        }

        float daylight = smoothstep(-0.18f, 0.12f, solarDir[1]);
        float sunset = clamp01(1f - Math.abs(solarDir[1]) / 0.28f) * smoothstep(-0.22f, 0.05f, solarDir[1]);
        float nightBrightness = clamp01(s.nightBrightness);
        float rain = resolveRainLevel(level);
        float rainDarkening = clamp01(s.rainDarkening);
        float userAlpha = clamp01(s.alpha);

        resolveSkyAndFogColors(state, daylight, sunset, skyRgb, fogRgb);
        precomputePaletteStops(solarDir, daylight, sunset, nightBrightness, rain, rainDarkening, useShaderClouds);

        int lightBucket = computeLightBucket(solarDir, daylight, sunset, rain, userAlpha, useShaderClouds);
        float fogR = fogRgb[0], fogG = fogRgb[1], fogB = fogRgb[2];

        int maxTileQuads = 0;
        int totalDrawn = 0;
        for (CloudEngine.Entry e : visibleOrder) {
            BufferMesh mesh = (BufferMesh) e.mesh;
            float offX = engine.regionWorldX(e.rx) - camXf;
            float offZ = engine.regionWorldZ(e.rz) - camZf;
            float farX = Math.max(Math.abs(offX), Math.abs(offX + regionSize));
            float farY = Math.max(Math.abs(minCloudY), Math.abs(maxCloudY));
            float farZ = Math.max(Math.abs(offZ), Math.abs(offZ + regionSize));
            boolean needsFog = (farX * farX + farY * farY + farZ * farZ) > fogStartSq;

            if (mesh.needsGpuBake(useShaderClouds, lightBucket, needsFog, camXf, camYf, camZf, fogEnd)) {
                bakeTileGpuBuffers(mesh, useShaderClouds, offX, camYf, offZ,
                        needsFog, fogStart, fogEndSq, fadeBand,
                        fogR, fogG, fogB, userAlpha, lightBucket,
                        camXf, camZf);
            }
            maxTileQuads = Math.max(maxTileQuads, Math.max(mesh.coreQuads(), mesh.edgeQuads()));
            totalDrawn += mesh.coreQuads() + mesh.edgeQuads();
        }

        if (maxTileQuads <= 0) {
            drawnQuads = 0;
            return;
        }
        drawnQuads = totalDrawn;

        var seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        seq.requestIndexCount(maxTileQuads * 6);
        GpuBuffer indexBuffer = seq.getBuffer();
        var indexType = seq.type();

        // Write one immutable-snapshot transform slice per visible tile and reuse across passes 1-3.
        visibleTransforms.clear();
        for (int i = 0, len = visibleOrder.size(); i < len; i++) {
            visibleTransforms.add(writeTileTransform(modelView, visibleOrder.get(i), camXf, camYf, camZf));
        }

        // Pass 1: Opaque core cloud body (near-to-far for Early-Z).
        if (compiledCore != null) {
            pass.setPipeline(compiledCore);
            pass.setIndexBuffer(indexBuffer, indexType);
            for (int i = 0, len = visibleOrder.size(); i < len; i++) {
                BufferMesh mesh = (BufferMesh) visibleOrder.get(i).mesh;
                int cq = mesh.coreQuads();
                if (cq <= 0 || mesh.coreVb() == null) {
                    continue;
                }
                pass.setUniform("DynamicTransforms", visibleTransforms.get(i));
                pass.setVertexBuffer(0, mesh.coreVb().slice());
                pass.drawIndexed(cq * 6, 1, 0, 0, 0);
            }
        }

        // Pass 2: Feathered translucent outer shell depth pre-pass (WRITE_NONE color mask, near-to-far).
        if (!edgeFallback && compiledEdgeDepth != null && compiledEdgeColor != null) {
            pass.setPipeline(compiledEdgeDepth);
            pass.setIndexBuffer(indexBuffer, indexType);
            for (int i = 0, len = visibleOrder.size(); i < len; i++) {
                BufferMesh mesh = (BufferMesh) visibleOrder.get(i).mesh;
                int eq = mesh.edgeQuads();
                if (eq <= 0 || mesh.edgeVb() == null) {
                    continue;
                }
                pass.setUniform("DynamicTransforms", visibleTransforms.get(i));
                pass.setVertexBuffer(0, mesh.edgeVb().slice());
                pass.drawIndexed(eq * 6, 1, 0, 0, 0);
            }
        }

        // Pass 3: Translucent outer shell color blend (far-to-near so translucent rims layer cleanly).
        if (compiledEdgeColor != null) {
            pass.setPipeline(compiledEdgeColor);
            pass.setIndexBuffer(indexBuffer, indexType);
            for (int i = visibleOrder.size() - 1; i >= 0; i--) {
                BufferMesh mesh = (BufferMesh) visibleOrder.get(i).mesh;
                int eq = mesh.edgeQuads();
                if (eq <= 0 || mesh.edgeVb() == null) {
                    continue;
                }
                pass.setUniform("DynamicTransforms", visibleTransforms.get(i));
                pass.setVertexBuffer(0, mesh.edgeVb().slice());
                pass.drawIndexed(eq * 6, 1, 0, 0, 0);
            }
        }
    }

    private GpuBufferSlice writeTileTransform(Matrix4f modelView, CloudEngine.Entry e,
                                             float camXf, float camYf, float camZf) {
        float offX = engine.regionWorldX(e.rx) - camXf;
        float offZ = engine.regionWorldZ(e.rz) - camZf;
        // Allocate a distinct Matrix4f per tile: DynamicGpuData.Transform stores the Matrix4fc
        // reference without copying and deduplicates consecutive calls via lastData.equals(data).
        Matrix4f tileMatrix = new Matrix4f(modelView).translate(offX, -camYf, offZ);
        return RenderSystem.getDynamicUniforms().writeTransform(tileMatrix);
    }

    private void bakeTileGpuBuffers(BufferMesh mesh, boolean useShaderClouds,
                                    float offX, float camYf, float offZ,
                                    boolean needsFog, float fogStart, float fogEndSq, float fadeBand,
                                    float fogR, float fogG, float fogB,
                                    float userAlpha, int lightBucket,
                                    float camXf, float camZf) {
        int quads = mesh.quadCount();
        if (quads <= 0) {
            mesh.storeGpuBake(null, 0, null, 0,
                    useShaderClouds, lightBucket, needsFog, camXf, camYf, camZf, (float) Math.sqrt(fogEndSq));
            return;
        }
        int vertexBytes = useShaderClouds ? SHADER_VERTEX_BYTES : VANILLA_VERTEX_BYTES;
        int maxBytes = quads * VERTS_PER_QUAD * vertexBytes;
        ByteBuffer coreBytes = acquireCoreStagingBuffer(maxBytes);
        ByteBuffer edgeBytes = acquireEdgeStagingBuffer(maxBytes);
        coreBytes.clear();
        edgeBytes.clear();

        float[] src = mesh.data();
        for (int q = 0; q < quads; q++) {
            int o = q * CloudEngine.VOLUME_FLOATS_PER_QUAD;
            float lx0 = src[o], ly0 = src[o + 1], lz0 = src[o + 2];
            float lx1 = src[o + 3], ly1 = src[o + 4], lz1 = src[o + 5];
            float lx2 = src[o + 6], ly2 = src[o + 7], lz2 = src[o + 8];
            float lx3 = src[o + 9], ly3 = src[o + 10], lz3 = src[o + 11];

            float d0Sq = 0f, d1Sq = 0f, d2Sq = 0f, d3Sq = 0f;
            if (needsFog) {
                float wx0 = lx0 + offX, wy0 = ly0 - camYf, wz0 = lz0 + offZ;
                float wx1 = lx1 + offX, wy1 = ly1 - camYf, wz1 = lz1 + offZ;
                float wx2 = lx2 + offX, wy2 = ly2 - camYf, wz2 = lz2 + offZ;
                float wx3 = lx3 + offX, wy3 = ly3 - camYf, wz3 = lz3 + offZ;
                d0Sq = wx0 * wx0 + wy0 * wy0 + wz0 * wz0;
                d1Sq = wx1 * wx1 + wy1 * wy1 + wz1 * wz1;
                d2Sq = wx2 * wx2 + wy2 * wy2 + wz2 * wz2;
                d3Sq = wx3 * wx3 + wy3 * wy3 + wz3 * wz3;
                if (d0Sq >= fogEndSq && d1Sq >= fogEndSq && d2Sq >= fogEndSq && d3Sq >= fogEndSq) {
                    continue;
                }
            }

            int faceDir = clampFaceDir(src[o + 12]);
            float bias = dirBias[faceDir];
            int packedNormal = PACKED_FACE_NORMALS[faceDir];
            float rawOpacity = clamp01(src[o + 13]);
            boolean isEdge = rawOpacity < 0.99f;
            float opacity = isEdge ? rawOpacity : 1.0f;
            ByteBuffer dst = isEdge ? edgeBytes : coreBytes;

            putLitVertex(dst, lx0, ly0, lz0, src[o + 14], bias, opacity, isEdge,
                    needsFog, d0Sq, fogStart, fadeBand, fogR, fogG, fogB, useShaderClouds, packedNormal);
            putLitVertex(dst, lx1, ly1, lz1, src[o + 15], bias, opacity, isEdge,
                    needsFog, d1Sq, fogStart, fadeBand, fogR, fogG, fogB, useShaderClouds, packedNormal);
            putLitVertex(dst, lx2, ly2, lz2, src[o + 16], bias, opacity, isEdge,
                    needsFog, d2Sq, fogStart, fadeBand, fogR, fogG, fogB, useShaderClouds, packedNormal);
            putLitVertex(dst, lx3, ly3, lz3, src[o + 17], bias, opacity, isEdge,
                    needsFog, d3Sq, fogStart, fadeBand, fogR, fogG, fogB, useShaderClouds, packedNormal);
        }

        coreBytes.flip();
        edgeBytes.flip();
        int coreQuads = (coreBytes.remaining() / vertexBytes) / VERTS_PER_QUAD;
        int edgeQuads = (edgeBytes.remaining() / vertexBytes) / VERTS_PER_QUAD;

        GpuBuffer coreVb = coreQuads > 0
                ? RenderSystem.getDevice().createBuffer(() -> "PixlSky tile core", GpuBuffer.USAGE_VERTEX, coreBytes)
                : null;
        GpuBuffer edgeVb = edgeQuads > 0
                ? RenderSystem.getDevice().createBuffer(() -> "PixlSky tile edge", GpuBuffer.USAGE_VERTEX, edgeBytes)
                : null;

        float fogEnd = (float) Math.sqrt(fogEndSq);
        mesh.storeGpuBake(coreVb, coreQuads, edgeVb, edgeQuads,
                useShaderClouds, lightBucket, needsFog, camXf, camYf, camZf, fogEnd);
    }

    public int drawnQuads() {
        return drawnQuads;
    }

    private ByteBuffer acquireCoreStagingBuffer(int requiredBytes) {
        if (coreStagingBuffer == null || coreStagingBuffer.capacity() < requiredBytes) {
            int alloc = Math.max(requiredBytes, 128 * 1024);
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

    /**
     * Precomputes the 3-stop cloud color gradient (shadow -> mid -> sunlit) and
     * directional face shading multipliers from the active sun/moon direction.
     * Caps peak luminance safely to prevent overexposed/fullbright clouds.
     */
    private void precomputePaletteStops(float[] solar, float daylight, float sunset,
                                        float nightBrightness, float rain, float rainDarkening,
                                        boolean shaderMode) {
        float lx = solar[0], ly = solar[1], lz = solar[2];
        // When sun drops below horizon, switch directional highlight toward the moon.
        if (ly < -0.05f) {
            lx = -lx;
            ly = Math.max(0.18f, -ly);
            lz = -lz;
        }
        float lLen = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (lLen > 1e-4f) {
            lx /= lLen;
            ly /= lLen;
            lz /= lLen;
        } else {
            lx = 0.35f;
            ly = 0.85f;
            lz = 0.40f;
        }

        float rainAtten = 1f - 0.55f * rain;
        float shaderDamp = shaderMode ? 0.90f : 1.0f;
        for (int f = 0; f < CloudMesher.FACE_COUNT; f++) {
            float dot = FACE_NX[f] * lx + FACE_NY[f] * ly + FACE_NZ[f] * lz;
            float face = f == CloudMesher.FACE_TOP ? 1.00f
                    : (f == CloudMesher.FACE_BOTTOM ? 0.70f
                    : (f == CloudMesher.FACE_EAST || f == CloudMesher.FACE_WEST ? 0.90f : 0.80f));
            float facing = clamp(dot * 0.5f * rainAtten + 0.62f, 0.20f, 1.00f);
            float weight = face * (0.76f + 0.24f * facing);
            dirBias[f] = clamp(weight, 0.64f, 1.00f) * shaderDamp;
        }

        float rainMul = rain > 0.01f ? (1f - rainDarkening * 0.65f * rain) : 1f;
        float stormDesat = rain > 0.01f ? (0.42f * rain) : 0f;
        float nightScale = clamp(nightBrightness / 0.30f, 0.25f, 1.5f);
        float exposureCap = shaderMode ? 0.88f : 0.95f;

        // CreateSky SkyFrame palette: sky-matched shadow undersides + warm sunset peak (1.0, 0.68, 0.42)
        float deepR = lerp(skyRgb[0], SHADOW_R, 0.38f);
        float deepG = lerp(skyRgb[1], SHADOW_G, 0.38f) + 0.04f * daylight * (1f - rain);
        float deepB = lerp(skyRgb[2], SHADOW_B, 0.38f);
        float midR = lerp(skyRgb[0], MID_R, 0.60f);
        float midG = lerp(skyRgb[1], MID_G, 0.60f) + 0.03f * daylight * (1f - rain);
        float midB = lerp(skyRgb[2], MID_B, 0.60f);

        computeStop(stopShadow, deepR, deepG, deepB,
                0.48f, 0.51f, 0.72f,
                0.095f * nightScale, 0.118f * nightScale, 0.175f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul, exposureCap);
        computeStop(stopMid, midR, midG, midB,
                0.76f, 0.72f, 0.80f,
                0.170f * nightScale, 0.205f * nightScale, 0.285f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul, exposureCap);
        computeStop(stopSunlit, SUNLIT_R, SUNLIT_G, SUNLIT_B,
                1.00f, 0.68f, 0.42f,
                0.340f * nightScale, 0.380f * nightScale, 0.500f * nightScale,
                daylight, sunset, rain, stormDesat, rainMul, exposureCap);
    }

    private static void computeStop(float[] out, float dayR, float dayG, float dayB,
                                    float sunSetR, float sunSetG, float sunSetB,
                                    float nightR, float nightG, float nightB,
                                    float daylight, float sunset,
                                    float rain, float stormDesat, float rainMul,
                                    float exposureCap) {
        float r = dayR;
        float g = dayG;
        float b = dayB;
        if (sunset > 0.001f) {
            float mix = sunset * 0.86f;
            r = lerp(r, sunSetR, mix);
            g = lerp(g, sunSetG, mix);
            b = lerp(b, sunSetB, mix);
        }
        r = lerp(nightR, r, daylight);
        g = lerp(nightG, g, daylight);
        b = lerp(nightB, b, daylight);

        if (rain > 0.01f) {
            float lum = r * 0.30f + g * 0.59f + b * 0.11f;
            r = lerp(r, lum * 0.93f, stormDesat) * rainMul;
            g = lerp(g, lum * 0.96f, stormDesat) * rainMul;
            b = lerp(b, lum * 1.03f, stormDesat) * rainMul;
        }
        out[0] = clamp(r, 0f, exposureCap);
        out[1] = clamp(g, 0f, exposureCap);
        out[2] = clamp(b, 0f, exposureCap);
    }

    private void putLitVertex(ByteBuffer bytes, float vx, float vy, float vz,
                              float light, float dirMul, float opacity, boolean isEdge,
                              boolean needsFog, float distSq, float fogStart, float fadeBand,
                              float fogR, float fogG, float fogB,
                              boolean includeNormal, int packedNormal) {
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
        float alpha = isEdge ? opacity : clamp01(opacity);
        if (needsFog) {
            float dist = (float) Math.sqrt(distSq);
            float fogFactor = clamp01((dist - fogStart) / fadeBand);
            if (!includeNormal) {
                cr = cr + (fogR - cr) * fogFactor;
                cg = cg + (fogG - cg) * fogFactor;
                cb = cb + (fogB - cb) * fogFactor;
            }
            if (isEdge || includeNormal) {
                alpha = alpha * (1f - fogFactor * 0.92f);
            }
        }
        bytes.putFloat(vx);
        bytes.putFloat(vy);
        bytes.putFloat(vz);
        bytes.putInt(packRgba(cr, cg, cb, alpha));
        if (includeNormal) {
            bytes.putInt(packedNormal);
        }
    }

    private static int computeLightBucket(float[] solar, float daylight, float sunset,
                                          float rain, float alpha, boolean shaderMode) {
        int h = shaderMode ? 1 : 0;
        h = 31 * h + Math.round(clamp01(daylight) * 48f);
        h = 31 * h + Math.round(clamp01(sunset) * 48f);
        h = 31 * h + Math.round(clamp01(rain) * 24f);
        h = 31 * h + Math.round(clamp01(alpha) * 32f);
        h = 31 * h + Math.round(solar[0] * 16f);
        h = 31 * h + Math.round(solar[1] * 16f);
        return h;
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

    private static int packNormal(float nx, float ny, float nz) {
        int bx = Math.round(clamp(nx, -1f, 1f) * 127f) & 0xFF;
        int by = Math.round(clamp(ny, -1f, 1f) * 127f) & 0xFF;
        int bz = Math.round(clamp(nz, -1f, 1f) * 127f) & 0xFF;
        if (LITTLE_ENDIAN) {
            return (bz << 16) | (by << 8) | bx;
        }
        return (bx << 24) | (by << 16) | (bz << 8);
    }

    /**
     * Frustum-culls a camera-relative tile AABB.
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
        try {
            if (renderSystemProjectionMethod != null) {
                return (Matrix4fc) renderSystemProjectionMethod.invoke(null);
            }
        } catch (Throwable ignored) {
            // Fall back to view-space frustum culling.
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

    /**
     * Resolves actual world-space sun/moon direction matching SkyRenderer's
     * rotateY(-90) * rotateX(sunAngle) * (0, +1, 0) convention.
     */
    private static void celestialDirection(LevelRenderState state, ClientLevel level, float[] out) {
        if (state != null && state.skyRenderState != null) {
            float angle = state.skyRenderState.sunAngle;
            float sx = (float) -Math.sin(angle);
            float sy = (float) Math.cos(angle);
            float sz = 0.14f;
            float len = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
            out[0] = sx / len;
            out[1] = sy / len;
            out[2] = sz / len;
            return;
        }
        float phase = (Math.floorMod(level.getOverworldClockTime(), 24000L) / 24000f)
                * (float) (Math.PI * 2.0);
        out[0] = (float) Math.cos(phase);
        out[1] = (float) Math.sin(phase);
        out[2] = 0.14f;
    }
}
