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
    private static final ForgeConfigSpec.IntValue BASE_Y, CELL_XZ, CELL_Y, LAYERS;
    private static final ForgeConfigSpec.DoubleValue DENSITY, DISTANCE, WIND, ALPHA, RAIN_DARKEN, NIGHT_BRIGHT;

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
