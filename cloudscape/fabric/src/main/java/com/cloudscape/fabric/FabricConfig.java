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
        try {
            if (Files.exists(file)) {
                String raw = Files.readString(file);
                CloudSettings loaded = GSON.fromJson(raw, CloudSettings.class);
                if (loaded != null) {
                    settings = loaded;
                    if (!raw.contains("disableShaderPackClouds")) {
                        settings.disableShaderPackClouds = true;
                        settings.yieldToVolumetricShaderClouds = false;
                        Files.writeString(file, GSON.toJson(settings));
                    } else if (!raw.contains("yieldToVolumetricShaderClouds") || !raw.contains("cloudQuality")) {
                        Files.writeString(file, GSON.toJson(settings));
                    }
                }
            } else if (Files.exists(legacyFile)) {
                CloudSettings loaded = GSON.fromJson(Files.readString(legacyFile), CloudSettings.class);
                if (loaded != null) {
                    settings = loaded;
                }
                Files.writeString(file, GSON.toJson(settings));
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
