package com.cloudscape.render;

import com.cloudscape.common.CloudEngine;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;

/**
 * One region's GPU mesh. Uploads the engine's raw quad soup as POSITION_COLOR
 * quads and draws it with the vanilla position-color core shader, which gives
 * us fog and blending for free. Original implementation, no mixins.
 */
public final class BufferMesh implements CloudEngine.Mesh {
    private final VertexBuffer buffer;
    private int quads;

    public BufferMesh() {
        this.buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
    }

    @Override
    public void upload(float[] data, int quadCount) {
        this.quads = quadCount;
        Tesselator tesselator = Tesselator.getInstance();
        BufferBuilder bb = tesselator.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int i = 0; i < quadCount; i++) {
            int o = i * CloudEngine.FLOATS_PER_QUAD;
            int sh = (int) (data[o + 12] * 255f) & 0xFF;
            for (int v = 0; v < 4; v++) {
                bb.addVertex(data[o + v * 3], data[o + v * 3 + 1], data[o + v * 3 + 2])
                        .setColor(sh, sh, sh, 255);
            }
        }
        MeshData mesh = bb.build();
        buffer.bind();
        buffer.upload(mesh);
        VertexBuffer.unbind();
    }

    @Override
    public int quadCount() {
        return quads;
    }

    public boolean isEmpty() {
        return quads <= 0;
    }

    public void draw(PoseStack.Pose pose, Matrix4f projection, ShaderInstance shader) {
        if (quads <= 0) {
            return;
        }
        buffer.bind();
        buffer.drawWithShader(pose.pose(), projection, shader);
    }

    @Override
    public void close() {
        buffer.close();
    }
}
