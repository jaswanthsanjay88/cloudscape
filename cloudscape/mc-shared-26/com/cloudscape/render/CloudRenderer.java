package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudMesher;
import com.cloudscape.common.CloudSettings;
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
 * Loader-neutral solid opaque render loop for MC 26.x (renderpearl draw path).
 * <p>
 * Frustum-culls cloud tiles, sorts visible tiles near-to-far for Early-Z,
 * shades each face direction (top 1.0, +/-X 0.85, +/-Z 0.75, bottom 0.65)
 * tinted by sun colour and sky ambient, fades distant vertices smoothly into
 * the live horizon fog/sky colour, and batches into a reusable staging buffer.
 */
public final class CloudRenderer {

    public interface SettingsSource {
        CloudSettings get();
    }

    /** POSITION_COLOR vertex: 3 packed floats + 4 RGBA bytes. */
    private static final int VERTEX_BYTES = 16;
    private static final int VERTS_PER_QUAD = 4;
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    /** Face direction indices: 0=+Y, 1=-Y, 2=+X, 3=-X, 4=+Z, 5=-Z. */
    private static final int FACE_COUNT = 6;
    private static final float[] FACE_NX = {0f, 0f, 1f, -1f, 0f, 0f};
    private static final float[] FACE_NY = {1f, -1f, 0f, 0f, 0f, 0f};
    private static final float[] FACE_NZ = {0f, 0f, 0f, 0f, 1f, -1f};
    private static final float[] FACE_BASE_SHADE = {1.00f, 0.65f, 0.85f, 0.85f, 0.75f, 0.75f};

    /** Conservative view-space frustum tangents used if projection matrix reflection is unavailable. */
    private static final float FALLBACK_HALF_TAN_Y = 1.25f;
    private static final float FALLBACK_HALF_TAN_X = 2.25f;

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;

    /** Three-slot vertex buffer ring for safe multi-frame GPU pipelining. */
    private final GpuBuffer[] vbRing = new GpuBuffer[3];
    private int vbIndex;
    private ByteBuffer stagingBuffer;
    private int drawnQuads;

    /** Reusable per-frame scratch buffers to avoid render-thread allocations. */
    private final List<CloudEngine.Entry> visibleOrder = new ArrayList<>(64);
    private final float[] faceR = new float[FACE_COUNT];
    private final float[] faceG = new float[FACE_COUNT];
    private final float[] faceB = new float[FACE_COUNT];
    private final int[] facePackedRgba = new int[FACE_COUNT];
    private final float[] fogRgb = new float[3];
    private final float[] skyRgb = new float[3];
    private final float[] solarDir = new float[3];
    private final Matrix4f clipMatrix = new Matrix4f();

    /** One-time cached reflective probes for optional MC 26.4 fog/projection fields. */
    private static volatile boolean reflectionInit;
    private static Method renderSystemProjectionMethod;
    private static Method renderSystemFogColorMethod;
    private static Field levelFogColorField;
    private static Field skyFogColorField;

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
     * @param pass  the level render pass we are called from (after translucent terrain)
     * @param oit   the pass's OIT stage
     * @param state level render state (camera, sky, weather)
     * @param level the client world (time, dimension)
     */
    public void render(RenderPass pass, OitStage oit, LevelRenderState state, ClientLevel level) {
        CloudSettings s = settings.get();
        if (!s.enabled || level == null || state == null || pass == null) {
            if (forcedVanillaOff) {
                mc().options.cloudStatus().set(savedCloudStatus);
                forcedVanillaOff = false;
            }
            drawnQuads = 0;
            return;
        }
        Minecraft mc = mc();

        // Stand aside for OptiFine's own custom clouds unless told not to.
        boolean optiFineWins = s.respectOptiFine && OptiFineCompat.detected();
        if (!optiFineWins && s.forceVanillaCloudsOff) {
            if (mc.options.cloudStatus().get() != CloudStatus.OFF) {
                savedCloudStatus = mc.options.cloudStatus().get();
                mc.options.cloudStatus().set(CloudStatus.OFF);
                forcedVanillaOff = true;
            }
        } else if (forcedVanillaOff) {
            mc.options.cloudStatus().set(savedCloudStatus);
            forcedVanillaOff = false;
        }
        if (optiFineWins) {
            drawnQuads = 0;
            return;
        }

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

        float camXf = (float) cam.x;
        float camYf = (float) cam.y;
        float camZf = (float) cam.z;
        int camRX = engine.camRegionX(camXf);
        int camRZ = engine.camRegionZ(camZf);
        float regionSize = Math.max(1f, engine.regionWorldSize());
        int radius = Math.max(1, (int) Math.ceil(s.cloudDistance / regionSize));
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

        float fogEnd = Math.max(64f, s.cloudDistance);
        float fogStart = fogEnd * 0.55f;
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

        // Sort near-to-far so the opaque depth-writing pipeline benefits from Early-Z.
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
        ByteBuffer bytes = acquireStagingBuffer(requiredBytes);
        bytes.clear();

        celestialDirection(level, solarDir);
        float daylight = smoothstep(-0.2f, 0.2f, solarDir[1]);
        float sunset = clamp01(1f - Math.abs(solarDir[1]) / 0.45f) * smoothstep(-0.25f, 0.05f, solarDir[1]);
        float nightBrightness = clamp01(s.nightBrightness);

        resolveSkyAndFogColors(state, daylight, sunset, skyRgb, fogRgb);
        precomputeFaceColors(solarDir, daylight, sunset, nightBrightness, skyRgb);

        float fogR = fogRgb[0];
        float fogG = fogRgb[1];
        float fogB = fogRgb[2];

        for (CloudEngine.Entry e : visibleOrder) {
            BufferMesh mesh = (BufferMesh) e.mesh;
            float[] src = mesh.data();
            float offX = engine.regionWorldX(e.rx) - camXf;
            float offZ = engine.regionWorldZ(e.rz) - camZf;

            // Check whether the entire tile sits inside fogStart (fast path: no per-vertex fog math).
            float farX = Math.max(Math.abs(offX), Math.abs(offX + regionSize));
            float farZ = Math.max(Math.abs(offZ), Math.abs(offZ + regionSize));
            boolean needsFog = (farX * farX + farZ * farZ) > fogStartSq;

            int quads = mesh.quadCount();
            if (!needsFog) {
                for (int q = 0; q < quads; q++) {
                    int o = q * CloudEngine.FLOATS_PER_QUAD;
                    int rgba = facePackedRgba[faceIndex(src[o + 12])];
                    for (int v = 0; v < VERTS_PER_QUAD; v++) {
                        int vo = o + v * 3;
                        bytes.putFloat(src[vo] + offX);
                        bytes.putFloat(src[vo + 1] - camYf);
                        bytes.putFloat(src[vo + 2] + offZ);
                        bytes.putInt(rgba);
                    }
                }
            } else {
                for (int q = 0; q < quads; q++) {
                    int o = q * CloudEngine.FLOATS_PER_QUAD;
                    float vx0 = src[o] + offX, vz0 = src[o + 2] + offZ;
                    float vx1 = src[o + 3] + offX, vz1 = src[o + 5] + offZ;
                    float vx2 = src[o + 6] + offX, vz2 = src[o + 8] + offZ;
                    float vx3 = src[o + 9] + offX, vz3 = src[o + 11] + offZ;

                    float d0Sq = vx0 * vx0 + vz0 * vz0;
                    float d1Sq = vx1 * vx1 + vz1 * vz1;
                    float d2Sq = vx2 * vx2 + vz2 * vz2;
                    float d3Sq = vx3 * vx3 + vz3 * vz3;
                    if (d0Sq >= fogEndSq && d1Sq >= fogEndSq && d2Sq >= fogEndSq && d3Sq >= fogEndSq) {
                        continue;
                    }

                    int fi = faceIndex(src[o + 12]);
                    float cr = faceR[fi];
                    float cg = faceG[fi];
                    float cb = faceB[fi];

                    putFoggedVertex(bytes, vx0, src[o + 1] - camYf, vz0, d0Sq, fogStart, fadeBand, cr, cg, cb, fogR, fogG, fogB);
                    putFoggedVertex(bytes, vx1, src[o + 4] - camYf, vz1, d1Sq, fogStart, fadeBand, cr, cg, cb, fogR, fogG, fogB);
                    putFoggedVertex(bytes, vx2, src[o + 7] - camYf, vz2, d2Sq, fogStart, fadeBand, cr, cg, cb, fogR, fogG, fogB);
                    putFoggedVertex(bytes, vx3, src[o + 10] - camYf, vz3, d3Sq, fogStart, fadeBand, cr, cg, cb, fogR, fogG, fogB);
                }
            }
        }
        bytes.flip();
        int vertexCount = bytes.remaining() / VERTEX_BYTES;
        int quads = vertexCount / VERTS_PER_QUAD;
        if (quads <= 0) {
            drawnQuads = 0;
            return;
        }

        // Rotate the vertex-buffer ring, then upload.
        GpuBuffer old = vbRing[vbIndex];
        GpuBuffer vb = RenderSystem.getDevice().createBuffer(
                () -> "Cloudscape vertices", GpuBuffer.USAGE_VERTEX, bytes);
        vbRing[vbIndex] = vb;
        vbIndex = (vbIndex + 1) % vbRing.length;
        if (old != null) {
            old.close();
        }
        drawnQuads = quads;

        // Draw through the custom opaque cloud pipeline.
        var compiled = RenderSystem.getCompiledPipelineNullable(CloudOpaquePipeline.get(), pass.activeSubpass());
        if (compiled == null) {
            return;
        }
        var transform = RenderSystem.getDynamicUniforms().writeTransform(modelView);
        var seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int indexCount = quads * 6;
        seq.requestIndexCount(indexCount);
        GpuBuffer indexBuffer = seq.getBuffer();

        pass.setPipeline(compiled);
        pass.setUniform("DynamicTransforms", transform);
        pass.setIndexBuffer(indexBuffer, seq.type());
        pass.setVertexBuffer(0, vb.slice());
        pass.drawIndexed(indexCount, 1, 0, 0, 0);
    }

    public int drawnQuads() {
        return drawnQuads;
    }

    private ByteBuffer acquireStagingBuffer(int requiredBytes) {
        if (stagingBuffer == null || stagingBuffer.capacity() < requiredBytes) {
            int alloc = Math.max(requiredBytes, 256 * 1024);
            stagingBuffer = ByteBuffer.allocateDirect(alloc).order(ByteOrder.nativeOrder());
        }
        return stagingBuffer;
    }

    private void releaseRing() {
        for (int i = 0; i < vbRing.length; i++) {
            if (vbRing[i] != null) {
                vbRing[i].close();
                vbRing[i] = null;
            }
        }
    }

    /**
     * Precomputes the lit RGB color for all 6 cardinal face directions once per frame.
     * Enforces directional face shading (top 1.0, +/-X 0.85, +/-Z 0.75, bottom 0.65)
     * tinted with sun colour and sky ambient so individual cloud cubes remain crisp.
     */
    private void precomputeFaceColors(float[] solar, float daylight, float sunset,
                                      float nightBrightness, float[] sky) {
        // Sun colour: crisp warm-white at noon, golden-amber near horizon, cool moon at night.
        float daySunR = 1.00f;
        float daySunG = lerp(0.99f, 0.68f, sunset);
        float daySunB = lerp(0.96f, 0.42f, sunset);
        float sunR = lerp(0.72f, daySunR, daylight);
        float sunG = lerp(0.80f, daySunG, daylight);
        float sunB = lerp(0.96f, daySunB, daylight);

        // Sky ambient: clean sky-tinted bounce light so undersides and shaded sides feel airy.
        float ambR = lerp(0.92f, sky[0], 0.28f);
        float ambG = lerp(0.94f, sky[1], 0.28f);
        float ambB = lerp(0.98f, sky[2], 0.28f);

        float brightness = nightBrightness + (1f - nightBrightness) * daylight;

        for (int i = 0; i < FACE_COUNT; i++) {
            float nx = FACE_NX[i];
            float ny = FACE_NY[i];
            float nz = FACE_NZ[i];
            float incidence = Math.max(0f, nx * solar[0] + ny * solar[1] + nz * solar[2]);

            float sunMix = ny > 0f ? 0.88f : (ny < 0f ? 0.25f : (0.52f + 0.28f * incidence));
            float tintR = lerp(ambR, sunR, sunMix);
            float tintG = lerp(ambG, sunG, sunMix);
            float tintB = lerp(ambB, sunB, sunMix);

            float dirShade = FACE_BASE_SHADE[i];
            if (ny == 0f) {
                dirShade = clamp01(dirShade + 0.04f * incidence * (0.35f + 0.65f * sunset));
            }

            float r = clamp01(dirShade * tintR * brightness);
            float g = clamp01(dirShade * tintG * brightness);
            float b = clamp01(dirShade * tintB * brightness);
            faceR[i] = r;
            faceG[i] = g;
            faceB[i] = b;
            facePackedRgba[i] = packRgba(r, g, b);
        }
    }

    private static int faceIndex(float shade) {
        if (shade >= 0.95f) return 0; // +Y top (1.00)
        if (shade <= 0.70f) return 1; // -Y bottom (0.65)
        if (shade >= 0.85f) return 2; // +X east (0.855)
        if (shade >= 0.80f) return 3; // -X west (0.845)
        if (shade >= 0.75f) return 4; // +Z south (0.755)
        return 5;                     // -Z north (0.745)
    }

    private static void putFoggedVertex(ByteBuffer bytes, float vx, float vy, float vz,
                                        float distSq, float fogStart, float fadeBand,
                                        float cr, float cg, float cb,
                                        float fogR, float fogG, float fogB) {
        float dist = (float) Math.sqrt(distSq);
        float t = clamp01((dist - fogStart) / fadeBand);
        float fogFactor = t * t * (3f - 2f * t);
        float r = cr + (fogR - cr) * fogFactor;
        float g = cg + (fogG - cg) * fogFactor;
        float b = cb + (fogB - cb) * fogFactor;
        bytes.putFloat(vx);
        bytes.putFloat(vy);
        bytes.putFloat(vz);
        bytes.putInt(packRgba(r, g, b));
    }

    private static int packRgba(float r, float g, float b) {
        int ir = (int) (clamp01(r) * 255f + 0.5f);
        int ig = (int) (clamp01(g) * 255f + 0.5f);
        int ib = (int) (clamp01(b) * 255f + 0.5f);
        if (LITTLE_ENDIAN) {
            return (0xFF << 24) | (ib << 16) | (ig << 8) | ir;
        }
        return (ir << 24) | (ig << 16) | (ib << 8) | 0xFF;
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
        // View-space behind-camera test (forward is -Z in view space):
        // find minimum vz across the AABB; if even the most-forward corner has vz > 0, it's behind us.
        float m02 = mv.m02(), m12 = mv.m12(), m22 = mv.m22(), m32 = mv.m32();
        float minVz = (m02 >= 0f ? m02 * minX : m02 * maxX)
                + (m12 >= 0f ? m12 * minY : m12 * maxY)
                + (m22 >= 0f ? m22 * minZ : m22 * maxZ)
                + m32;
        if (minVz > 1f) {
            return false;
        }

        if (clip != null) {
            // Left, right, bottom, top clip planes (identical for standard and reverse-Z projections).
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

        // Fallback: conservative 4-side view-space frustum directly from mv.
        float m00 = mv.m00(), m10 = mv.m10(), m20 = mv.m20(), m30 = mv.m30();
        float m01 = mv.m01(), m11 = mv.m11(), m21 = mv.m21(), m31 = mv.m31();

        // Left: vx - vz * (-halfTanX) >= 0  -> vx + (-vz) * halfTanX >= 0 -> vx - vz * halfTanX >= 0?
        // For forward vz < 0, in-frustum means: -(-vz)*hx <= vx <= (-vz)*hx, i.e.:
        //   left:   vx - vz * hx >= 0  (since -vz > 0)
        //   right: -vx - vz * hx >= 0
        //   bottom: vy - vz * hy >= 0
        //   top:   -vy - vz * hy >= 0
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
     * Resolves both the ambient sky colour and the horizon fog colour.
     * Never allows daytime clouds to fade to black even if skyRenderState.skyColor
     * is dark or uninitialized in a given render pass.
     */
    private static void resolveSkyAndFogColors(LevelRenderState state, float daylight, float sunset,
                                               float[] outSky, float[] outFog) {
        ensureReflectionInit(state);

        // Fallback Minecraft Overworld sky & horizon fog colours by solar elevation.
        float fallbackSkyR = lerp(0.05f, lerp(0.47f, 0.72f, sunset), daylight);
        float fallbackSkyG = lerp(0.07f, lerp(0.66f, 0.50f, sunset), daylight);
        float fallbackSkyB = lerp(0.14f, lerp(1.00f, 0.44f, sunset), daylight);

        float fallbackHorizonR = lerp(0.05f, lerp(0.75f, 0.88f, sunset), daylight);
        float fallbackHorizonG = lerp(0.07f, lerp(0.85f, 0.62f, sunset), daylight);
        float fallbackHorizonB = lerp(0.13f, lerp(1.00f, 0.48f, sunset), daylight);

        boolean hasSky = false;
        Vector3fc sky = state.skyRenderState == null ? null : state.skyRenderState.skyColor;
        if (sky != null) {
            float sx = clamp01(sky.x());
            float sy = clamp01(sky.y());
            float sz = clamp01(sky.z());
            // Guard against uninitialized (0,0,0) skyColor during daytime.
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

        // First try to read the live engine fog colour if exposed on RenderSystem or render state.
        if (tryReadLiveFogColor(state, outFog) && (outFog[0] + outFog[1] + outFog[2] > 0.02f || daylight <= 0.05f)) {
            return;
        }

        // Otherwise blend live sky colour toward the brighter horizon haze so distant
        // clouds disappear seamlessly into the Overworld horizon instead of darkening.
        if (hasSky) {
            outFog[0] = clamp01(lerp(outSky[0], fallbackHorizonR, 0.48f));
            outFog[1] = clamp01(lerp(outSky[1], fallbackHorizonG, 0.48f));
            outFog[2] = clamp01(lerp(outSky[2], fallbackHorizonB, 0.48f));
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
