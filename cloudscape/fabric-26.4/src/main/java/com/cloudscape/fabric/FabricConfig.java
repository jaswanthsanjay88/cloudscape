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
        Path file = FabricLoader.getInstance().getConfigDir().resolve("cloudscape.json");
        CloudSettings settings = new CloudSettings();
        settings.baseY = 192;
        settings.cellSizeXZ = 2;
        settings.cellSizeY = 2;
        settings.layers = 140;
        settings.cloudDistance = 1536f;
        settings.alpha = 1f;
        try {
            if (Files.exists(file)) {
                CloudSettings loaded = GSON.fromJson(Files.readString(file), CloudSettings.class);
                if (loaded != null) {
                    if (loaded.cellSizeXZ == 4 && loaded.cellSizeY == 4 && loaded.layers == 51) {
                        loaded.cellSizeXZ = 2;
                        loaded.cellSizeY = 2;
                        loaded.layers = 140;
                        Files.writeString(file, GSON.toJson(loaded));
                    }
                    settings = loaded;
                }
            } else {
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(settings));
            }
        } catch (IOException | RuntimeException e) {
            CloudscapeFabricClient.LOGGER.warn("[Cloudscape] Could not read cloudscape.json; using defaults", e);
        }
        return settings;
    }
}
