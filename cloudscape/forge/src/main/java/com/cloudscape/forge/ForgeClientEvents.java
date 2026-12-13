package com.cloudscape.forge;

import com.cloudscape.render.BufferMesh;
import com.cloudscape.render.CloudRenderer;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/** Forge client glue: hooks the shared renderer into the level render stages. */
@Mod.EventBusSubscriber(modid = CloudscapeForge.MODID, value = Dist.CLIENT)
public final class ForgeClientEvents {
    private static CloudRenderer renderer;

    private ForgeClientEvents() {
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        // Vanilla clouds draw between translucent geometry and particles;
        // this stage is the closest hook without touching vanilla classes.
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRIPWIRE_BLOCKS) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        ForgeConfig.copy();
        if (renderer == null) {
            renderer = new CloudRenderer(BufferMesh::new, () -> ForgeConfig.SETTINGS);
        }
        // Forge 1.21.1 hands the model-view as a Matrix4f; wrap it so the
        // shared renderer can keep using PoseStack on both loaders.
        PoseStack poseStack = new PoseStack();
        poseStack.mulPose(event.getPoseStack());
        renderer.render(level, event.getCamera(), poseStack, event.getProjectionMatrix());
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel().isClientSide() && renderer != null) {
            renderer.clear();
        }
    }
}
