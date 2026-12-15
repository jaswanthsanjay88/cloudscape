package com.cloudscape.render;

import com.cloudscape.common.ModCompat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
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

import java.util.Optional;

public final class CloudOpaquePipeline {
    private enum Key {
        CLOUDS_CORE,
        CLOUDS_EDGE_DEPTH,
        CLOUDS_EDGE_COLOR,
        POST_CLOUDS_CORE,
        POST_CLOUDS_EDGE_DEPTH,
        POST_CLOUDS_EDGE_COLOR,
        SHADER_CLOUDS_CORE,
        SHADER_CLOUDS_EDGE_DEPTH,
        SHADER_CLOUDS_EDGE_COLOR
    }

    private static final ColorTargetState DEPTH_ONLY_COLOR =
            new ColorTargetState(Optional.empty(), ColorTargetState.WRITE_NONE);

    private static volatile RenderPipeline corePipeline;
    private static volatile RenderPipeline edgeDepthPipeline;
    private static volatile RenderPipeline edgeColorPipeline;
    private static volatile RenderPipeline postCorePipeline;
    private static volatile RenderPipeline postEdgeDepthPipeline;
    private static volatile RenderPipeline postEdgeColorPipeline;
    private static volatile RenderPipeline shaderCorePipeline;
    private static volatile RenderPipeline shaderEdgeDepthPipeline;
    private static volatile RenderPipeline shaderEdgeColorPipeline;

    private CloudOpaquePipeline() {
    }

    /** Returns true when Iris provides its POSITION_COLOR_NORMAL cloud vertex format. */
    public static boolean hasShaderCloudsFormat() {
        return ModCompat.getIrisCloudsVertexFormat() instanceof VertexFormat;
    }

    /** Backwards-compatible alias for the opaque cloud core pipeline. */
    public static RenderPipeline get() {
        return core();
    }

    /** Main cloud body (no-shader path): opaque color write + reverse-Z depth test & write. */
    public static RenderPipeline core() {
        RenderPipeline cached = corePipeline;
        if (cached != null) {
            return cached;
        }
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
        corePipeline = pipeline;
        return pipeline;
    }

    /** Depth-only pre-pass for outer edge puffs (no-shader path) so hidden inner faces never bleed through. */
    public static RenderPipeline edgeDepthPrepass() {
        RenderPipeline cached = edgeDepthPipeline;
        if (cached != null) {
            return cached;
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.CLOUDS_EDGE_DEPTH, "pixlsky_edge_depth_prepass", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "edge_depth_prepass"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(DEPTH_ONLY_COLOR)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, false);
        edgeDepthPipeline = pipeline;
        return pipeline;
    }

    /** Translucent outer edge pass (no-shader path) tested against the depth pre-pass. */
    public static RenderPipeline edgeTranslucent() {
        RenderPipeline cached = edgeColorPipeline;
        if (cached != null) {
            return cached;
        }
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
        edgeColorPipeline = pipeline;
        return pipeline;
    }

    /** Post-shader-composite cloud body (not registered with Iris, uses vanilla position_color cleanly after final pass). */
    public static RenderPipeline postCore() {
        RenderPipeline cached = postCorePipeline;
        if (cached != null) {
            return cached;
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.POST_CLOUDS_CORE, "pixlsky_post_clouds_core", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "post_opaque_clouds"))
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
        postCorePipeline = pipeline;
        return pipeline;
    }

    /** Depth-only pre-pass for outer edge puffs in post-shader-composite mode. */
    public static RenderPipeline postEdgeDepthPrepass() {
        RenderPipeline cached = postEdgeDepthPipeline;
        if (cached != null) {
            return cached;
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.POST_CLOUDS_EDGE_DEPTH, "pixlsky_post_edge_depth_prepass", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "post_edge_depth_prepass"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, DefaultVertexFormat.POSITION_COLOR)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(DEPTH_ONLY_COLOR)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        postEdgeDepthPipeline = pipeline;
        return pipeline;
    }

    /** Translucent outer edge pass in post-shader-composite mode tested against pre-pass depth. */
    public static RenderPipeline postEdgeTranslucent() {
        RenderPipeline cached = postEdgeColorPipeline;
        if (cached != null) {
            return cached;
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.POST_CLOUDS_EDGE_COLOR, "pixlsky_post_edge_translucent", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "post_edge_translucent"))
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
        postEdgeColorPipeline = pipeline;
        return pipeline;
    }

    /** Shader-pack cloud body routed through Iris's gbuffers_clouds program with per-vertex normals. */
    public static RenderPipeline shaderCore() {
        RenderPipeline cached = shaderCorePipeline;
        if (cached != null) {
            return cached;
        }
        if (!(ModCompat.getIrisCloudsVertexFormat() instanceof VertexFormat cloudsFmt)) {
            return core();
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.SHADER_CLOUDS_CORE, "pixlsky_shader_clouds_core", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "shader_clouds_core"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, cloudsFmt)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(ColorTargetState.DEFAULT)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, true);
        shaderCorePipeline = pipeline;
        return pipeline;
    }

    /** Depth-only pre-pass for shader-pack outer edge puffs with Iris's cloud vertex format. */
    public static RenderPipeline shaderEdgeDepthPrepass() {
        RenderPipeline cached = shaderEdgeDepthPipeline;
        if (cached != null) {
            return cached;
        }
        if (!(ModCompat.getIrisCloudsVertexFormat() instanceof VertexFormat cloudsFmt)) {
            return edgeDepthPrepass();
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.SHADER_CLOUDS_EDGE_DEPTH, "pixlsky_shader_edge_depth_prepass", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "shader_edge_depth_prepass"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, cloudsFmt)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(DEPTH_ONLY_COLOR)
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, true);
        shaderEdgeDepthPipeline = pipeline;
        return pipeline;
    }

    /** Translucent outer edge pass routed through Iris's gbuffers_clouds program with per-vertex normals. */
    public static RenderPipeline shaderEdgeTranslucent() {
        RenderPipeline cached = shaderEdgeColorPipeline;
        if (cached != null) {
            return cached;
        }
        if (!(ModCompat.getIrisCloudsVertexFormat() instanceof VertexFormat cloudsFmt)) {
            return edgeTranslucent();
        }
        RenderPipeline pipeline = RenderPipelines.dynamicPipeline(Key.SHADER_CLOUDS_EDGE_COLOR, "pixlsky_shader_edge_translucent", ignored ->
                RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath("pixlsky", "shader_edge_translucent"))
                        .withVertexShader("core/position_color")
                        .withFragmentShader("core/position_color")
                        .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                        .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                        .withVertexBinding(0, cloudsFmt)
                        .withPrimitiveTopology(PrimitiveTopology.QUADS)
                        .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                        .withCull(false)
                        .build());
        ModCompat.assignIrisPipeline(pipeline, true);
        shaderEdgeColorPipeline = pipeline;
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
