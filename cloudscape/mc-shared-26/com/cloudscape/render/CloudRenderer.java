package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.cloudscape.common.CloudSettings;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Loader-neutral render loop for MC 26.x (renderpearl draw path).
 * <p>
 * Every visible region is batched into one camera-relative POSITION_COLOR
 * buffer and drawn with a single indexed call through the custom opaque
 * pipeline. The transform comes from the level pass's own model-view uniform,
 * so no per-region pose work is needed. Original implementation, no mixins.
 * <p>
 * Draw sequence follows the vanilla indexed render-pass pattern.
 */
public final class CloudRenderer {

    public interface SettingsSource {
        CloudSettings get();
    }

    /** POSITION_COLOR vertex: 3 packed floats + 4 RGBA bytes. */
    private static final int VERTEX_BYTES = 16;
    private static final int VERTS_PER_QUAD = 4;

    private final CloudEngine engine;
    private final SettingsSource settings;
    private ClientLevel boundLevel;
    private long lastFrameNanos;
    private boolean forcedVanillaOff;
    private CloudStatus savedCloudStatus;

    /** Two-slot vertex buffer ring; GPU keeps using last frame's buffer while we fill the next. */
    private final GpuBuffer[] vbRing = new GpuBuffer[2];
    private int vbIndex;
    private int drawnQuads;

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
     * @param oit   the pass's OIT stage, fed straight into the pipeline factory
     * @param state level render state (camera, sky, weather)
     * @param level the client world (rain levels, dimension)
     */
    public void render(RenderPass pass, OitStage oit, LevelRenderState state, ClientLevel level) {
        CloudSettings s = settings.get();
        if (!s.enabled || level == null || state == null || pass == null) {
            if (forcedVanillaOff) {
                mc().options.cloudStatus().set(savedCloudStatus);
                forcedVanillaOff = false;
            }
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

        Vec3 cam = state.cameraRenderState == null ? Vec3.ZERO : state.cameraRenderState.pos;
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

        float camXf = (float) cam.x;
        float camZf = (float) cam.z;
        int camRX = engine.camRegionX(camXf);
        int camRZ = engine.camRegionZ(camZf);
        int regionSize = Math.max(1, s.cellSizeXZ * engine.regionCells());
        int radius = Math.max(1, (int) Math.ceil(s.cloudDistance / regionSize));
        engine.gc(camRX, camRZ, radius);
        engine.ensure(camRX, camRZ, radius);
        engine.rebuildSome(2); // amortized remeshing: at most two regions per frame

        // Collect visible regions, far-to-near so blending layers correctly.
        List<CloudEngine.Entry> order = new ArrayList<>();
        for (CloudEngine.Entry e : engine.regions()) {
            if (Math.abs(e.rx - camRX) <= radius && Math.abs(e.rz - camRZ) <= radius
                    && e.mesh != null && !((BufferMesh) e.mesh).isEmpty()) {
                order.add(e);
            }
        }
        final float fx = camXf, fz = camZf;
        order.sort(Comparator.comparingDouble((CloudEngine.Entry e) -> {
            float dx = engine.regionWorldX(e.rx) + s.cellSizeXZ * 4f - fx;
            float dz = engine.regionWorldZ(e.rz) + s.cellSizeXZ * 4f - fz;
            return -(dx * dx + dz * dz);
        }));
        if (order.isEmpty()) {
            releaseRing();
            drawnQuads = 0;
            return;
        }

        float[] solar = celestialDirection(level);

        // Pack every region into one camera-relative vertex buffer.
        int totalQuads = 0;
        for (CloudEngine.Entry e : order) {
            totalQuads += ((BufferMesh) e.mesh).quadCount();
        }
        ByteBuffer bytes = ByteBuffer.allocateDirect(totalQuads * VERTS_PER_QUAD * VERTEX_BYTES)
                .order(ByteOrder.nativeOrder());

        float fogEnd = s.cloudDistance;
        float fogStart = s.cloudDistance * 0.55f;
        float fadeBand = Math.max(1f, fogEnd - fogStart);

        float[] skyTint = skyTint(state);
        int sr = (int) (clamp01(skyTint[0]) * 255f);
        int sg = (int) (clamp01(skyTint[1]) * 255f);
        int sb = (int) (clamp01(skyTint[2]) * 255f);
        float[] faceColor = new float[3];
        float daylight = smoothstep(-0.2f, 0.2f, solar[1]);
        float nightBrightness = clamp01(s.nightBrightness);

        for (CloudEngine.Entry e : order) {
            BufferMesh mesh = (BufferMesh) e.mesh;
            float[] src = mesh.data();
            float offX = engine.regionWorldX(e.rx) - camXf;
            float offZ = engine.regionWorldZ(e.rz) - camZf;
            int quads = mesh.quadCount();
            for (int q = 0; q < quads; q++) {
                int o = q * CloudEngine.FLOATS_PER_QUAD;
                // Per-quad distance fade replaces the old shader fog.
                float cx = (src[o] + src[o + 3] + src[o + 6] + src[o + 9]) * 0.25f + offX;
                float cz = (src[o + 2] + src[o + 5] + src[o + 8] + src[o + 11]) * 0.25f + offZ;
                float dist = (float) Math.sqrt(cx * cx + cz * cz);
                float fade = clamp01(1f - (dist - fogStart) / fadeBand);
                if (fade <= 0f) {
                    continue;
                }
                faceColor(src, o, solar, daylight, nightBrightness, faceColor);
                int cloudR = (int) (clamp01(faceColor[0]) * 255f);
                int cloudG = (int) (clamp01(faceColor[1]) * 255f);
                int cloudB = (int) (clamp01(faceColor[2]) * 255f);
                int cr = (int) (cloudR * fade + sr * (1f - fade));
                int cg = (int) (cloudG * fade + sg * (1f - fade));
                int cb = (int) (cloudB * fade + sb * (1f - fade));
                for (int v = 0; v < VERTS_PER_QUAD; v++) {
                    int vo = o + v * 3;
                    bytes.putFloat(src[vo] + offX);          // camera-relative X
                    bytes.putFloat(src[vo + 1] - (float) cam.y); // camera-relative Y
                    bytes.putFloat(src[vo + 2] + offZ);      // camera-relative Z
                    bytes.put((byte) cr).put((byte) cg).put((byte) cb).put((byte) 255);
                }
            }
        }
        bytes.flip();
        int vertexCount = bytes.remaining() / VERTEX_BYTES;
        int quads = vertexCount / VERTS_PER_QUAD;
        if (quads <= 0) {
            releaseRing();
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
        var transform = RenderSystem.getDynamicUniforms()
                .writeTransform(RenderSystem.getModelViewMatrixCopy());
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

    private void releaseRing() {
        for (int i = 0; i < vbRing.length; i++) {
            if (vbRing[i] != null) {
                vbRing[i].close();
                vbRing[i] = null;
            }
        }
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

    private static float smoothstep(float edge0, float edge1, float value) {
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static float[] celestialDirection(ClientLevel level) {
        float phase = (Math.floorMod(level.getOverworldClockTime(), 24000L) / 24000f)
                * (float) (Math.PI * 2.0);
        return new float[]{(float) Math.cos(phase), (float) Math.sin(phase), 0f};
    }

    private static void faceColor(float[] quad, int offset, float[] solar,
                                  float daylight, float nightBrightness, float[] out) {
        float nx = 0f, ny = 0f, nz = 0f;
        if (quad[offset + 1] == quad[offset + 4]
                && quad[offset + 1] == quad[offset + 7]
                && quad[offset + 1] == quad[offset + 10]) {
            ny = quad[offset + 3] != quad[offset] ? 1f : -1f;
        } else if (quad[offset] == quad[offset + 3]
                && quad[offset] == quad[offset + 6]
                && quad[offset] == quad[offset + 9]) {
            nx = quad[offset + 5] != quad[offset + 2] ? 1f : -1f;
        } else {
            nz = quad[offset + 3] != quad[offset] ? 1f : -1f;
        }

        float incidence = Math.max(0f, nx * solar[0] + ny * solar[1] + nz * solar[2]);
        if (ny > 0f) {
            out[0] = 0.96f + 0.03f * incidence;
            out[1] = 0.98f + 0.02f * incidence;
            out[2] = 1f;
        } else if (ny < 0f) {
            out[0] = 0.68f + 0.04f * incidence;
            out[1] = 0.75f + 0.04f * incidence;
            out[2] = 0.88f + 0.04f * incidence;
        } else {
            float sunset = clamp01(1f - Math.abs(solar[1]) / 0.55f);
            float warmSide = incidence * sunset;
            float shadowSide = sunset > 0.15f && incidence <= 0.02f ? 1f : 0f;
            float baseR = 0.80f - 0.10f * shadowSide;
            float baseG = 0.88f - 0.15f * shadowSide;
            float baseB = 0.97f - 0.06f * shadowSide;
            float warmAmount = warmSide * 0.8f;
            out[0] = baseR + (1f - baseR) * warmAmount;
            out[1] = baseG + (0.52f - baseG) * warmAmount;
            out[2] = baseB + (0.42f - baseB) * warmAmount;
        }

        float ambient = nightBrightness + (1f - nightBrightness) * daylight;
        float moonLift = ny > 0f ? 0.04f * (1f - daylight) : 0f;
        out[0] = clamp01(out[0] * ambient + moonLift);
        out[1] = clamp01(out[1] * ambient + moonLift);
        out[2] = clamp01(out[2] * ambient + moonLift);
    }

    private static float[] skyTint(LevelRenderState state) {
        Vector3fc sky = state.skyRenderState == null ? null : state.skyRenderState.skyColor;
        if (sky == null) {
            return new float[]{0.5f, 0.7f, 1f};
        }
        return new float[]{sky.x(), sky.y(), sky.z()};
    }
}
