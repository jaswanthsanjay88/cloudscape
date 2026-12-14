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
 * shades faces with a soft luminous sky palette (noon: top #F8FBFF, sunlit side
 * #E4F0FF, shaded side #C5DBF8, bottom #AFC8EE) plus subtle neighbour-count
 * crevice ambient occlusion and rain-only darkening, fades distant vertices
 * smoothly into the live horizon fog/sky colour, and batches into a reusable
 * direct staging buffer.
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
    private static final int FACE_COUNT = CloudMesher.FACE_COUNT;
    private static final int AO_LEVELS = CloudMesher.AO_LEVELS;
    private static final int LUT_SIZE = CloudMesher.SHADE_LUT_SIZE;
    private static final float[] FACE_NX = {0f, 0f, 1f, -1f, 0f, 0f};
    private static final float[] FACE_NY = {1f, -1f, 0f, 0f, 0f, 0f};
    private static final float[] FACE_NZ = {0f, 0f, 0f, 0f, 1f, -1f};

    /** Exact noon target palette: top #F8FBFF, sunlit #E4F0FF, shaded #C5DBF8, bottom #AFC8EE. */
    private static final float TOP_R = 248f / 255f, TOP_G = 251f / 255f, TOP_B = 255f / 255f;
    private static final float SUNLIT_R = 228f / 255f, SUNLIT_G = 240f / 255f, SUNLIT_B = 255f / 255f;
    private static final float SHADED_R = 197f / 255f, SHADED_G = 219f / 255f, SHADED_B = 248f / 255f;
    private static final float BOTTOM_R = 175f / 255f, BOTTOM_G = 200f / 255f, BOTTOM_B = 238f / 255f;

    /** Cool sky-tinted AO crevice multipliers (open=1.0, 1-neighbour crease, 2+-neighbour crevice). */
    private static final float[] AO_MUL_R = {1.000f, 0.935f, 0.870f};
    private static final float[] AO_MUL_G = {1.000f, 0.950f, 0.900f};
    private static final float[] AO_MUL_B = {1.000f, 0.975f, 0.945f};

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
    private final float[] lutR = new float[LUT_SIZE];
    private final float[] lutG = new float[LUT_SIZE];
    private final float[] lutB = new float[LUT_SIZE];
    private final int[] lutPackedRgba = new int[LUT_SIZE];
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
        float daylight = smoothstep(-0.25f, 0.02f, solarDir[1]);
        float sunset = clamp01(1f - Math.abs(solarDir[1]) / 0.42f) * smoothstep(-0.22f, 0.02f, solarDir[1]);
        float nightBrightness = clamp01(s.nightBrightness);
        float rain = resolveRainLevel(level);
        float rainDarkening = clamp01(s.rainDarkening);

        resolveSkyAndFogColors(state, daylight, sunset, skyRgb, fogRgb);
        precomputeFaceColors(solarDir, daylight, sunset, nightBrightness, rain, rainDarkening);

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
                    int rgba = lutPackedRgba[shadeLutIndex(src[o + 12])];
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

                    int li = shadeLutIndex(src[o + 12]);
                    float cr = lutR[li];
                    float cg = lutG[li];
                    float cb = lutB[li];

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
     * Precomputes the 18-entry (6 face directions x 3 AO levels) colour LUT once per frame.
     * <p>
     * Clear noon targets:
     * <ul>
     *   <li>Top (+Y): #F8FBFF</li>
     *   <li>Sunlit side: #E4F0FF</li>
     *   <li>Shaded side: #C5DBF8</li>
     *   <li>Bottom (-Y): #AFC8EE</li>
     * </ul>
     * Crevices (ao = 1, 2) darken gently with a cool sky-blue tint. Rain darkening
     * applies strictly when rain > 0.01 (never in clear weather).
     */
    private void precomputeFaceColors(float[] solar, float daylight, float sunset,
                                      float nightBrightness, float rain, float rainDarkening) {
        // Horizontal key-light azimuth: follows the sun east->west and maintains a gentle
        // high-noon tilt so sunlit sides (#E4F0FF) and shaded sides (#C5DBF8) remain distinct at noon.
        float keyX = solar[0] + 0.55f * Math.max(0f, solar[1]);
        float keyZ = 0.45f;
        float keyLen = (float) Math.sqrt(keyX * keyX + keyZ * keyZ);
        float sunHx = keyLen > 1e-4f ? keyX / keyLen : 0.774f;
        float sunHz = keyLen > 1e-4f ? keyZ / keyLen : 0.633f;

        float brightness = nightBrightness + (1f - nightBrightness) * daylight;
        // Apply rain darkening strictly when it is actually raining.
        float rainMul = rain > 0.01f ? (1f - rainDarkening * 0.65f * rain) : 1f;
        float stormDesat = rain > 0.01f ? (0.40f * rain) : 0f;

        // Warm golden sunset highlight and cool periwinkle twilight shadow (matches sunset reference).
        float warmR = 1.00f, warmG = 0.89f, warmB = 0.75f;
        float twiR = 0.69f, twiG = 0.75f, twiB = 0.93f;

        for (int face = 0; face < FACE_COUNT; face++) {
            float nx = FACE_NX[face];
            float ny = FACE_NY[face];
            float nz = FACE_NZ[face];

            float baseR, baseG, baseB;
            float sunExposure;
            if (ny > 0f) {
                baseR = TOP_R;
                baseG = TOP_G;
                baseB = TOP_B;
                sunExposure = 0.85f;
            } else if (ny < 0f) {
                baseR = BOTTOM_R;
                baseG = BOTTOM_G;
                baseB = BOTTOM_B;
                sunExposure = 0.10f;
            } else {
                // Map side alignment with key azimuth smoothly to [0..1] between shaded (#C5DBF8)
                // and sunlit (#E4F0FF), keeping perpendicular faces subtly separated for crisp cubes.
                float dot = nx * sunHx + nz * sunHz;
                float sideLight = clamp01((dot + 0.774f) / 1.548f);
                baseR = lerp(SHADED_R, SUNLIT_R, sideLight);
                baseG = lerp(SHADED_G, SUNLIT_G, sideLight);
                baseB = lerp(SHADED_B, SUNLIT_B, sideLight);
                sunExposure = sideLight;
            }

            // Smooth sunrise/sunset shift (zero effect at noon when sunset == 0).
            if (sunset > 0.001f) {
                float targetR = lerp(twiR, warmR, sunExposure);
                float targetG = lerp(twiG, warmG, sunExposure);
                float targetB = lerp(twiB, warmB, sunExposure);
                float mix = sunset * 0.72f;
                baseR = lerp(baseR, targetR, mix);
                baseG = lerp(baseG, targetG, mix);
                baseB = lerp(baseB, targetB, mix);
            }

            // Cool moonlight shift at night (zero effect at noon when daylight == 1).
            float nightCoolR = lerp(0.84f, 1.00f, daylight);
            float nightCoolG = lerp(0.90f, 1.00f, daylight);
            float nightCoolB = lerp(1.04f, 1.00f, daylight);
            baseR *= brightness * nightCoolR;
            baseG *= brightness * nightCoolG;
            baseB *= brightness * nightCoolB;

            // Rain-only storm darkening & slight cool overcast desaturation.
            if (rain > 0.01f) {
                float lum = baseR * 0.30f + baseG * 0.59f + baseB * 0.11f;
                baseR = lerp(baseR, lum * 0.94f, stormDesat) * rainMul;
                baseG = lerp(baseG, lum * 0.97f, stormDesat) * rainMul;
                baseB = lerp(baseB, lum * 1.03f, stormDesat) * rainMul;
            }

            for (int ao = 0; ao < AO_LEVELS; ao++) {
                int idx = face * AO_LEVELS + ao;
                float r = clamp01(baseR * AO_MUL_R[ao]);
                float g = clamp01(baseG * AO_MUL_G[ao]);
                float b = clamp01(baseB * AO_MUL_B[ao]);
                lutR[idx] = r;
                lutG[idx] = g;
                lutB[idx] = b;
                lutPackedRgba[idx] = packRgba(r, g, b);
            }
        }
    }

    private static int shadeLutIndex(float code) {
        int idx = (int) (code + 0.5f);
        if (idx < 0) return 0;
        if (idx >= LUT_SIZE) return LUT_SIZE - 1;
        return idx;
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

        float fallbackHorizonR = lerp(0.05f, lerp(0.75f, 0.88f, sunset), daylight);
        float fallbackHorizonG = lerp(0.07f, lerp(0.85f, 0.62f, sunset), daylight);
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
            return;
        }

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
