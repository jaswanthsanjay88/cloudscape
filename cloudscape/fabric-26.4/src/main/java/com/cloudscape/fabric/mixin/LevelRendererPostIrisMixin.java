package com.cloudscape.fabric.mixin;

import com.cloudscape.fabric.CloudscapeFabricClient;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders PixlSky clouds after Iris finishes composite and final post-processing,
 * testing against mainRenderTarget's scene depth without getting overwritten by
 * finalPassRenderer or discarded by shader-pack gbuffers_clouds.
 */
@Mixin(value = LevelRenderer.class, priority = 1100)
public abstract class LevelRendererPostIrisMixin {
    @Shadow
    private LevelRenderState levelRenderState;

    @Inject(
            method = "render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V",
            at = @At("RETURN")
    )
    private void pixlsky$renderAfterIrisFinal(
            GraphicsResourceAllocator allocator,
            boolean renderOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice worldFog,
            boolean renderBlockOutline,
            CallbackInfo ci) {
        CloudscapeFabricClient.renderPostIris(this.levelRenderState, worldFog);
    }
}
