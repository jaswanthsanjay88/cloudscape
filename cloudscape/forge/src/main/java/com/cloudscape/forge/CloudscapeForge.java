package com.cloudscape.forge;

import com.cloudscape.render.OptiFineCompat;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Cloudscape — big blocky 3D clouds. Client-side only; does nothing on servers. */
@Mod(CloudscapeForge.MODID)
public class CloudscapeForge {
    public static final String MODID = "cloudscape";
    public static final Logger LOGGER = LoggerFactory.getLogger("Cloudscape");

    public CloudscapeForge() {
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, ForgeConfig.SPEC);
        if (OptiFineCompat.detected()) {
            LOGGER.info("[Cloudscape] OptiFine detected - standing aside so its own custom clouds render. Set respectOptiFine=false in the client config to override.");
        }
    }
}
