package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;

/**
 * One region's cloud mesh for MC 26.3. Holds only the raw quad soup
 * (12 position floats + 1 shade float per quad, region-local coordinates);
 * the batching into camera-relative vertices happens per frame in
 * {@link CloudQuads}, which emits through the vanilla submit system.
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
