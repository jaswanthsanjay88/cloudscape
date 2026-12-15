package com.cloudscape.render;

import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.DebugPrimitiveRenderPipelineVariant;
import net.minecraft.resources.Identifier;

public final class CloudOpaquePipeline {
    private enum Key {
        CLOUDS_CORE,
        CLOUDS_EDGE_DEPTH,
        CLOUDS_EDGE_COLOR
    }

    private CloudOpaquePipeline() {
    }

    /** Backwards-compatible alias for the opaque cloud core pipeline. */
    public static RenderPipeline get() {
        return core();
    }

    /** Main cloud body: opaque color write + reverse-Z depth test & write. */
    public static RenderPipeline core() {
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.CLOUDS_CORE, "pixlsky_opaque_clouds", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "opaque_clouds"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(ColorTargetState.DEFAULT)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, false);
        return pipeline;
    }

    /** Depth-only pre-pass for outer edge puffs so hidden inner faces never bleed through. */
    public static RenderPipeline edgeDepthPrepass() {
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.CLOUDS_EDGE_DEPTH, "pixlsky_edge_depth_prepass", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "edge_depth_prepass"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(ColorTargetState.DEFAULT)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, false);
        return pipeline;
    }

    /** Translucent outer edge pass (~70% opacity) tested against the depth pre-pass. */
    public static RenderPipeline edgeTranslucent() {
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.CLOUDS_EDGE_COLOR, "pixlsky_edge_translucent", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "edge_translucent"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, false);
        return pipeline;
    }

    /**
     * Built-in vanilla quad pipeline fallback when a shader mod blocks or does
     * not override custom dynamic pipelines.
     */
    public static RenderPipeline vanillaFallback(OitStage oit) {
        OitStage stage = oit != null ? oit : OitStage.TRANSMITTANCE;
        return RenderPipelines.debugPrimitive(
                new RenderPipelines.DebugPrimitiveParameters(DebugPrimitiveRenderPipelineVariant.QUADS, stage));
    }
}
