package com.cloudscape.common;

/**
 * Runtime-tunable cloud parameters. Loaders hydrate this from their own
 * config stores (ForgeConfigSpec / JSON) and the renderer reads it live.
 */
public class CloudSettings {
    public boolean enabled = true;
    /** World height of the bottom cloud layer. */
    public int baseY = 192;
    /** Horizontal size of one cloud voxel, in blocks. */
    public int cellSizeXZ = 4;
    /** Vertical size of one cloud voxel, in blocks. */
    public int cellSizeY = 4;
    /** Maximum stack height of a cloud column, in voxels (60 * 4 = 240 blocks). */
    public int layers = 60;
    /** Coverage: fraction of sky the noise field turns into clouds (higher = fewer clouds). */
    public float density = 0.55f;
    /** Render radius in blocks; fog blends clouds to sky from 700 to 2200 blocks. */
    public float cloudDistance = 2200f;
    /** Drift speed in blocks per second. */
    public float windSpeed = 3.0f;
    /** Base opacity of cloud faces. */
    public float alpha = 1.00f;
    /** How much rain/storms darken the clouds (0..1). */
    public float rainDarkening = 0.5f;
    /** Brightness multiplier for the blue-ish night tint. */
    public float nightBrightness = 0.30f;
    /** If OptiFine is installed, let its own custom-cloud renderer win. */
    public boolean respectOptiFine = true;
    /** Force the vanilla "Clouds" video setting to OFF while this mod's clouds are active. */
    public boolean forceVanillaCloudsOff = true;

    /** Render radius measured in mesher regions. */
    public int regionRadius() {
        int cells = Math.max(1, (int) Math.ceil(cloudDistance / Math.max(1, cellSizeXZ)));
        return Math.max(1, (int) Math.ceil(cells / (float) 8));
    }

    public int maxLayers() {
        return Math.max(1, Math.min(12, layers));
    }

    public int maxVolumeLayers() {
        return Math.max(5, Math.min(64, layers));
    }
}
