package com.cloudscape.forge;

import com.cloudscape.common.CloudSettings;
import com.cloudscape.render.OptiFineCompat;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;

/** Client config: ForgeConfigSpec hydrated into the shared CloudSettings. */
@Mod.EventBusSubscriber(modid = CloudscapeForge.MODID, bus = Mod.EventBusSubscriber.Bus.MOD, value = net.minecraftforge.api.distmarker.Dist.CLIENT)
public final class ForgeConfig {
    public static final CloudSettings SETTINGS = new CloudSettings();
    public static final ForgeConfigSpec SPEC;

    private static final ForgeConfigSpec.BooleanValue ENABLED, RESPECT_OPTIFINE, FORCE_OFF;
    private static final ForgeConfigSpec.BooleanValue SHADER_SUPPORT, YIELD_TO_SHADER_CLOUDS, YIELD_TO_VOLUMETRIC_SHADER_CLOUDS, DISABLE_SHADER_PACK_CLOUDS;
    private static final ForgeConfigSpec.BooleanValue DH_SUPPORT, VOXY_SUPPORT, DISABLE_LOD_CLOUDS;
    private static final ForgeConfigSpec.IntValue BASE_Y, CELL_XZ, CELL_Y, LAYERS, CLOUD_QUALITY;
    private static final ForgeConfigSpec.DoubleValue DENSITY, DISTANCE, WIND, ALPHA, RAIN_DARKEN, NIGHT_BRIGHT, LOD_DISTANCE;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        b.comment("Big blocky 3D clouds.").push("clouds");
        ENABLED = b.comment("Master switch for the 3D clouds.").define("enabled", true);
        BASE_Y = b.comment("World height of the bottom cloud layer.").defineInRange("baseHeight", 192, 32, 384);
        CELL_XZ = b.comment("Horizontal size of one cloud block, in blocks.").defineInRange("cellSizeXZ", 16, 4, 64);
        CELL_Y = b.comment("Vertical size of one cloud block, in blocks.").defineInRange("cellSizeY", 8, 2, 32);
        LAYERS = b.comment("Maximum height of a cloud stack, in cloud blocks.").defineInRange("layers", 5, 1, 12);
        DENSITY = b.comment("Coverage. Higher = fewer, sparser clouds.").defineInRange("density", 0.55, 0.05, 0.95);
        DISTANCE = b.comment("Render radius in blocks; clouds fade into fog at this distance.").defineInRange("cloudDistance", 768.0, 128.0, 4096.0);
        WIND = b.comment("Drift speed in blocks per second.").defineInRange("windSpeed", 3.0, 0.0, 64.0);
        ALPHA = b.comment("Base opacity of the clouds.").defineInRange("opacity", 0.78, 0.1, 1.0);
        RAIN_DARKEN = b.comment("How much rain/storms darken the clouds.").defineInRange("rainDarkening", 0.5, 0.0, 1.0);
        NIGHT_BRIGHT = b.comment("Brightness of the blue-ish night tint.").defineInRange("nightBrightness", 0.30, 0.05, 1.0);
        RESPECT_OPTIFINE = b.comment("If OptiFine is installed, let its own custom clouds win instead of ours.").define("respectOptiFine", true);
        FORCE_OFF = b.comment("Force the vanilla 'Clouds' video setting to OFF while our clouds render.").define("forceVanillaCloudsOff", true);
        SHADER_SUPPORT = b.comment("Enable Iris / Oculus shader compatibility (shadow-pass guard, shader-safe fog).").define("shaderSupport", true);
        YIELD_TO_SHADER_CLOUDS = b.comment("Stand aside when an Iris / Oculus shaderpack is active so shaderpack clouds render instead.").define("yieldToShaderClouds", false);
        YIELD_TO_VOLUMETRIC_SHADER_CLOUDS = b.comment("Automatically stand aside when the active shader pack renders its own volumetric clouds (prevents double-cloud stacking).").define("yieldToVolumetricShaderClouds", false);
        DISABLE_SHADER_PACK_CLOUDS = b.comment("Automatically disable the active Iris / Oculus shader pack's built-in clouds so PixlSky clouds render cleanly instead.").define("disableShaderPackClouds", true);
        CLOUD_QUALITY = b.comment("Edge detail quality: 0 = Classic, 1 = Smooth feathered edges, 2 = High detail.").defineInRange("cloudQuality", 2, 0, 2);
        DH_SUPPORT = b.comment("Enable Distant Horizons LOD compatibility.").define("distantHorizonsSupport", true);
        VOXY_SUPPORT = b.comment("Enable Voxy LOD compatibility.").define("voxySupport", true);
        DISABLE_LOD_CLOUDS = b.comment("Suppress Distant Horizons' built-in cloud layer while PixlSky renders.").define("disableLodModClouds", true);
        LOD_DISTANCE = b.comment("Cloud distance override when Distant Horizons or Voxy is active (0 = auto LOD horizon).").defineInRange("lodCloudDistance", 0.0, 0.0, 8192.0);
        b.pop();
        SPEC = b.build();
    }

    /** Copies config values into the live settings object. Cheap enough to call per frame. */
    public static void copy() {
        SETTINGS.enabled = ENABLED.get();
        SETTINGS.baseY = BASE_Y.get();
        SETTINGS.cellSizeXZ = CELL_XZ.get();
        SETTINGS.cellSizeY = CELL_Y.get();
        SETTINGS.layers = LAYERS.get();
        SETTINGS.density = DENSITY.get().floatValue();
        SETTINGS.cloudDistance = DISTANCE.get().floatValue();
        SETTINGS.windSpeed = WIND.get().floatValue();
        SETTINGS.alpha = ALPHA.get().floatValue();
        SETTINGS.rainDarkening = RAIN_DARKEN.get().floatValue();
        SETTINGS.nightBrightness = NIGHT_BRIGHT.get().floatValue();
        SETTINGS.respectOptiFine = RESPECT_OPTIFINE.get();
        SETTINGS.forceVanillaCloudsOff = FORCE_OFF.get();
        SETTINGS.shaderSupport = SHADER_SUPPORT.get();
        SETTINGS.yieldToShaderClouds = YIELD_TO_SHADER_CLOUDS.get();
        SETTINGS.yieldToVolumetricShaderClouds = YIELD_TO_VOLUMETRIC_SHADER_CLOUDS.get();
        SETTINGS.disableShaderPackClouds = DISABLE_SHADER_PACK_CLOUDS.get();
        SETTINGS.cloudQuality = CLOUD_QUALITY.get();
        SETTINGS.distantHorizonsSupport = DH_SUPPORT.get();
        SETTINGS.voxySupport = VOXY_SUPPORT.get();
        SETTINGS.disableLodModClouds = DISABLE_LOD_CLOUDS.get();
        SETTINGS.lodCloudDistance = LOD_DISTANCE.get().floatValue();
    }

    @SubscribeEvent
    public static void onConfigLoadOrReload(ModConfigEvent.Reloading event) {
        copy();
    }

    private ForgeConfig() {
        if (OptiFineCompat.detected()) {
            // logged by the main mod class; kept here so the config never links OptiFine classes
        }
    }
}
