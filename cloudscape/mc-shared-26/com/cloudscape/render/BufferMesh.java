package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.mojang.renderpearl.api.buffers.GpuBuffer;

/**
 * One region's cloud mesh for MC 26.x.
 * <p>
 * Holds the region-local quad soup from {@link CloudEngine} and caches the
 * baked GPU vertex buffers ({@code coreVb} and {@code edgeVb}) across frames so
 * steady-state rendering performs zero per-frame CPU remeshing or GPU buffer
 * allocations. Wind drift is applied via per-tile transform uniforms.
 */
public final class BufferMesh implements CloudEngine.Mesh {
    private float[] data = new float[0];
    private int quads;
    private int meshVersion;

    private GpuBuffer coreVb;
    private int coreQuads;
    private GpuBuffer edgeVb;
    private int edgeQuads;
    private int bakedVersion = -1;
    private boolean bakedShaderFormat;
    private int bakedLightBucket;
    private boolean bakedFogBand;
    private float bakedFogCamX;
    private float bakedFogCamY;
    private float bakedFogCamZ;
    private float bakedFogEnd;

    @Override
    public void upload(float[] data, int quadCount) {
        this.data = data;
        this.quads = quadCount;
        this.meshVersion++;
        releaseGpuBuffers();
    }

    public float[] data() {
        return data;
    }

    @Override
    public int quadCount() {
        return quads;
    }

    public boolean isEmpty() {
        return quads <= 0;
    }

    public int meshVersion() {
        return meshVersion;
    }

    public GpuBuffer coreVb() {
        return coreVb;
    }

    public int coreQuads() {
        return coreQuads;
    }

    public GpuBuffer edgeVb() {
        return edgeVb;
    }

    public int edgeQuads() {
        return edgeQuads;
    }

    public boolean needsGpuBake(boolean shaderFormat, int lightBucket, boolean inFogBand,
                                float camX, float camY, float camZ, float fogEnd) {
        if (bakedVersion != meshVersion || bakedShaderFormat != shaderFormat || bakedLightBucket != lightBucket) {
            return true;
        }
        if (bakedFogBand != inFogBand || Math.abs(bakedFogEnd - fogEnd) > 2f) {
            return true;
        }
        if (inFogBand) {
            float dx = camX - bakedFogCamX;
            float dy = camY - bakedFogCamY;
            float dz = camZ - bakedFogCamZ;
            return (dx * dx + dy * dy + dz * dz) > (24f * 24f);
        }
        return false;
    }

    public void storeGpuBake(GpuBuffer coreVb, int coreQuads,
                             GpuBuffer edgeVb, int edgeQuads,
                             boolean shaderFormat, int lightBucket, boolean inFogBand,
                             float camX, float camY, float camZ, float fogEnd) {
        if (this.coreVb != null && this.coreVb != coreVb) {
            this.coreVb.close();
        }
        if (this.edgeVb != null && this.edgeVb != edgeVb) {
            this.edgeVb.close();
        }
        this.coreVb = coreVb;
        this.coreQuads = coreQuads;
        this.edgeVb = edgeVb;
        this.edgeQuads = edgeQuads;
        this.bakedVersion = this.meshVersion;
        this.bakedShaderFormat = shaderFormat;
        this.bakedLightBucket = lightBucket;
        this.bakedFogBand = inFogBand;
        this.bakedFogCamX = camX;
        this.bakedFogCamY = camY;
        this.bakedFogCamZ = camZ;
        this.bakedFogEnd = fogEnd;
    }

    public void releaseGpuBuffers() {
        if (coreVb != null) {
            coreVb.close();
            coreVb = null;
        }
        if (edgeVb != null) {
            edgeVb.close();
            edgeVb = null;
        }
        coreQuads = 0;
        edgeQuads = 0;
        bakedVersion = -1;
    }

    @Override
    public void close() {
        releaseGpuBuffers();
        data = new float[0];
        quads = 0;
        meshVersion++;
    }
}
