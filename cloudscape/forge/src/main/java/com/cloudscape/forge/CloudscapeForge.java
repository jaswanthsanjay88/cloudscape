package com.cloudscape.forge;

import com.cloudscape.common.ModCompat;
import com.cloudscape.render.OptiFineCompat;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** PixlSky — big blocky 3D clouds. Client-side only; does nothing on servers. */
@Mod(CloudscapeForge.MODID)
public class CloudscapeForge {
    public static final String MODID = "pixlsky";
    public static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");

    public CloudscapeForge() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, ForgeConfig.SPEC);
        if (OptiFineCompat.detected()) {
            LOGGER.info("[PixlSky] OptiFine detected - standing aside so its own custom clouds render. Set respectOptiFine=false in the client config to override.");
        }
        if (ModCompat.isShaderModLoaded()) {
            LOGGER.info("[PixlSky] Iris / Oculus shader mod detected - shadow-pass guard and shader-safe rendering enabled.");
        }
        if (ModCompat.isDistantHorizonsLoaded()) {
            LOGGER.info("[PixlSky] Distant Horizons detected - LOD horizon and cloud coordination enabled.");
        }
        if (ModCompat.isVoxyLoaded()) {
            LOGGER.info("[PixlSky] Voxy detected - LOD horizon compatibility enabled.");
        }
    }
}
