package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;

/**
 * One region's cloud mesh for MC 26.x. Holds only the raw quad soup
 * (12 position floats + face direction + edge opacity + 4 per-vertex light
 * floats per quad, region-local coordinates); the GPU upload happens once per
 * frame in {@link CloudRenderer}, which batches every visible region into
 * camera-relative core and depth-prepassed edge-puff draws.
 */
public final class BufferMesh implements CloudEngine.Mesh {
    private float[] data = new float[0];
    private int quads;

    @Override
    public void upload(float[] data, int quadCount) {
        this.data = data;
        this.quads = quadCount;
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

    @Override
    public void close() {
        data = new float[0];
        quads = 0;
    }
}
