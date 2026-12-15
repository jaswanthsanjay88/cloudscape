package com.cloudscape.fabric;

import com.cloudscape.common.CloudSettings;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Simple JSON config (Fabric has no config UI contract; keep it dependency-free). */
public final class FabricConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private FabricConfig() {
    }

    public static CloudSettings load() {
        Path configDir = FabricLoader.getInstance().getConfigDir();
        Path file = configDir.resolve("pixlsky.json");
        Path legacyFile = configDir.resolve("cloudscape.json");
        CloudSettings settings = new CloudSettings();
        settings.baseY = 192;
        settings.cellSizeXZ = 4;
        settings.cellSizeY = 4;
        settings.layers = 60;
        settings.cloudDistance = 2200f;
        settings.alpha = 1f;
        try {
            Path sourceFile = Files.exists(file) ? file : (Files.exists(legacyFile) ? legacyFile : null);
            if (sourceFile != null) {
                String raw = Files.readString(sourceFile);
                CloudSettings loaded = GSON.fromJson(raw, CloudSettings.class);
                if (loaded != null) {
                    boolean migrated = !Files.exists(file)
                            || !raw.contains("yieldToVolumetricShaderClouds")
                            || !raw.contains("disableShaderPackClouds")
                            || !raw.contains("cloudQuality");
                    if (!raw.contains("disableShaderPackClouds")) {
                        loaded.disableShaderPackClouds = true;
                        loaded.yieldToVolumetricShaderClouds = false;
                        migrated = true;
                    }
                    if ((loaded.cellSizeXZ == 2 && loaded.cellSizeY == 2 && loaded.layers == 140)
                            || (loaded.cellSizeXZ == 4 && loaded.cellSizeY == 4 && loaded.layers == 51)) {
                        loaded.cellSizeXZ = 4;
                        loaded.cellSizeY = 4;
                        loaded.layers = 60;
                        migrated = true;
                    }
                    if (Math.abs(loaded.cloudDistance - 1536f) < 1f) {
                        loaded.cloudDistance = 2200f;
                        migrated = true;
                    }
                    if (migrated) {
                        Files.writeString(file, GSON.toJson(loaded));
                    }
                    settings = loaded;
                }
            } else {
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(settings));
            }
        } catch (IOException | RuntimeException e) {
            CloudscapeFabricClient.LOGGER.warn("[PixlSky] Could not read pixlsky.json; using defaults", e);
        }
        return settings;
    }
}
