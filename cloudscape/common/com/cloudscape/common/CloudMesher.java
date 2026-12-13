package com.cloudscape.common;

import java.util.Arrays;

/**
 * Turns the cloud density field into exposed quads. The legacy builder keeps
 * its 2D column model; the 26.x builder samples a 3D field with a vertical
 * envelope and emits only the outside of occupied cells.
 */
public final class CloudMesher {
    public static final int REGION_CELLS = 8;
    public static final int VOLUME_REGION_CELLS = 32;
    private static final float MAX_CLOUD_HEIGHT = 150f;
    private static final float COVER_SCALE = 250f;
    private static final float COVER_START = 0.58f;
    private static final float COVER_END = 0.75f;

    private final Noise2D noise = new Noise2D(0x5CA1E5L);
    private long volumeSeed = 0x5CA1E5L;

    public void setSeed(long seed) {
        noise.setSeed(seed);
        volumeSeed = seed;
    }

    private int hRaw(int px, int pz, CloudSettings s) {
        float n = noise.sample(px, pz);
        if (n <= s.density) {
            return 0;
        }
        int max = s.maxLayers();
        float t = (n - s.density) / (1f - s.density);
        return 1 + (int) Math.min(max - 1f, t * (max - 1f));
    }

    /** Smoothed column height: rises at most one voxel above the lowest raw neighbor. */
    private int hSmooth(int px, int pz, CloudSettings s) {
        int h = hRaw(px, pz, s);
        if (h == 0) {
            return 0;
        }
        int m = Math.min(hRaw(px - 1, pz, s),
                Math.min(hRaw(px + 1, pz, s),
                        Math.min(hRaw(px, pz - 1, s), hRaw(px, pz + 1, s))));
        return Math.min(h, m + 1);
    }

    /**
     * Builds one region. (rx, rz) are region coordinates in pattern space;
     * (offX, offZ) are the integer wind offset in cells. Coordinates are
     * region-local blocks with the origin at the region's min corner.
     */
    public float[] buildRegion(int rx, int rz, int offX, int offZ, CloudSettings s) {
        int n = REGION_CELLS;
        int w = n + 2; // one-cell ring so border cells see their neighbors
        int[] col = new int[w * w];
        for (int z = -1; z <= n; z++) {
            for (int x = -1; x <= n; x++) {
                col[(z + 1) * w + (x + 1)] = hSmooth(rx * n + x + offX, rz * n + z + offZ, s);
            }
        }

        float[] out = new float[n * n * s.maxLayers() * 6 * CloudEngine.FLOATS_PER_QUAD];
        int quads = 0;
        float cs = s.cellSizeXZ, cy = s.cellSizeY, base = s.baseY;

        for (int dz = 0; dz < n; dz++) {
            for (int dx = 0; dx < n; dx++) {
                int h = col[(dz + 1) * w + (dx + 1)];
                if (h <= 0) {
                    continue;
                }
                float x0 = dx * cs, z0 = dz * cs, x1 = x0 + cs, z1 = z0 + cs;
                int east = (dz + 1) * w + (dx + 2);
                int west = (dz + 1) * w + dx;
                int south = (dz + 2) * w + (dx + 1);
                int north = dz * w + (dx + 1);

                for (int ly = 0; ly < h; ly++) {
                    float y0 = base + ly * cy, y1 = y0 + cy;
                    if (ly + 1 >= h) { // top
                        quads = push(out, quads,
                                x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1, 1.00f);
                    }
                    if (ly == 0) { // bottom, never covered
                        quads = push(out, quads,
                                x0, y0, z0, x0, y0, z1, x1, y0, z1, x1, y0, z0, 0.62f);
                    }
                    if (col[east] <= ly) {
                        quads = push(out, quads,
                                x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0, 0.85f);
                    }
                    if (col[west] <= ly) {
                        quads = push(out, quads,
                                x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1, 0.85f);
                    }
                    if (col[south] <= ly) {
                        quads = push(out, quads,
                                x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 0.74f);
                    }
                    if (col[north] <= ly) {
                        quads = push(out, quads,
                                x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, 0.74f);
                    }
                }
            }
        }
        return quads == 0 ? EMPTY : Arrays.copyOf(out, quads * CloudEngine.FLOATS_PER_QUAD);
    }

    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s) {
        int n = VOLUME_REGION_CELLS;
        int w = n + 2;
        int layers = volumeLayerCount(s);
        float cs = Math.max(1, s.cellSizeXZ);
        float cy = Math.max(1, s.cellSizeY);
        boolean[] occupied = new boolean[w * w * layers];
        float[] densities = new float[w * w];
        float[] heights = new float[w * w];

        for (int z = -1; z <= n; z++) {
            for (int x = -1; x <= n; x++) {
                float worldX = (rx * n + x + offX + 0.5f) * cs;
                float worldZ = (rz * n + z + offZ + 0.5f) * cs;
                int column = (z + 1) * w + x + 1;
                float cover = fractal2(worldX / COVER_SCALE, worldZ / COVER_SCALE);
                float density = smoothstep(COVER_START, COVER_END, cover);
                densities[column] = density;
                heights[column] = 30f + 120f * density * density;
                if (density == 0f) {
                    continue;
                }
                for (int y = 0; y < layers; y++) {
                    float worldY = s.baseY + (y + 0.5f) * cy;
                    occupied[index(x + 1, y, z + 1, w)] =
                            volumeOccupied(worldX, worldY, worldZ,
                                    density, heights[column], s);
                }
            }
        }

        int faceCount = 0;
        for (int y = 0; y < layers; y++) {
            for (int z = 0; z < n; z++) {
                for (int x = 0; x < n; x++) {
                    if (!occupied[index(x + 1, y, z + 1, w)]) {
                        continue;
                    }
                    faceCount += exposedFaces(occupied, x + 1, y, z + 1, w, layers);
                }
            }
        }

        if (faceCount == 0) {
            return EMPTY;
        }

        float[] out = new float[faceCount * CloudEngine.FLOATS_PER_QUAD];
        int quads = emitGreedyFaces(occupied, n, w, layers, cs, cy, s.baseY, out);
        return quads == faceCount ? out
                : Arrays.copyOf(out, quads * CloudEngine.FLOATS_PER_QUAD);
    }

    public String debugCrossSection(CloudSettings s) {
        int layers = volumeLayerCount(s);
        float cs = Math.max(1, s.cellSizeXZ);
        float cy = Math.max(1, s.cellSizeY);
        int centerX = 0, centerZ = 0;
        float bestCoverage = 0f;
        for (int z = -128; z <= 128; z += 4) {
            for (int x = -128; x <= 128; x += 4) {
                float cover = fractal2((x + 0.5f) * cs / COVER_SCALE,
                        (z + 0.5f) * cs / COVER_SCALE);
                float density = smoothstep(COVER_START, COVER_END, cover);
                if (density > bestCoverage) {
                    bestCoverage = density;
                    centerX = x;
                    centerZ = z;
                }
            }
        }

        StringBuilder section = new StringBuilder();
        section.append("3D cloud density section (x-y at z=")
                .append(centerZ * cs).append(", coverage=").append(bestCoverage).append(")\n");
        for (int y = layers - 1; y >= 0; y--) {
            section.append(String.format("%02d ", y));
            for (int x = centerX - 24; x <= centerX + 24; x++) {
                float worldX = (x + 0.5f) * cs;
                float worldY = s.baseY + (y + 0.5f) * cy;
                float worldZ = (centerZ + 0.5f) * cs;
                float cover = fractal2(worldX / COVER_SCALE, worldZ / COVER_SCALE);
                float density = smoothstep(COVER_START, COVER_END, cover);
                float height = 30f + 120f * density * density;
                section.append(volumeOccupied(worldX, worldY, worldZ, density, height, s) ? '#' : ' ');
            }
            section.append('\n');
        }
        return section.toString();
    }

    private boolean volumeOccupied(float x, float y, float z,
                                   float density, float height, CloudSettings s) {
        if (density == 0f) {
            return false;
        }

        float h = (y - s.baseY) / height;
        if (h < 0f || h > 1f) {
            return false;
        }

        float n = fractal3(x / 48f, y / 32f, z / 48f);
        return density * (1f - h * h) + 0.6f * (n - 0.5f) > 0.3f;
    }

    private int volumeLayerCount(CloudSettings s) {
        return (int) Math.ceil(MAX_CLOUD_HEIGHT / (float) Math.max(1, s.cellSizeY));
    }

    private float fractal2(float x, float z) {
        float sum = 0f, amplitude = 1f, amplitudeSum = 0f;
        for (int octave = 0; octave < 4; octave++) {
            sum += valueNoise2(x, z) * amplitude;
            amplitudeSum += amplitude;
            x *= 2f;
            z *= 2f;
            amplitude *= 0.5f;
        }
        return sum / amplitudeSum;
    }

    private float valueNoise2(float x, float z) {
        int x0 = floor(x), z0 = floor(z);
        float fx = fade(x - x0), fz = fade(z - z0);
        float a = lerp(random2(x0, z0), random2(x0 + 1, z0), fx);
        float b = lerp(random2(x0, z0 + 1), random2(x0 + 1, z0 + 1), fx);
        return lerp(a, b, fz);
    }

    private float random2(int x, int z) {
        long h = volumeSeed ^ (long) x * 0x9E3779B97F4A7C15L
                ^ (long) z * 0xC2B2AE3D27D4EB4FL ^ 0xD6E8FEB86659FD93L;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return (int) ((h >>> 40) & 0xFFFFFF) / (float) (1 << 24);
    }

    private float fractal3(float x, float y, float z) {
        float sum = 0f, amplitude = 1f, amplitudeSum = 0f;
        for (int octave = 0; octave < 5; octave++) {
            sum += valueNoise3(x, y, z) * amplitude;
            amplitudeSum += amplitude;
            x *= 2f;
            y *= 2f;
            z *= 2f;
            amplitude *= 0.5f;
        }
        return sum / amplitudeSum;
    }

    private float valueNoise3(float x, float y, float z) {
        int x0 = floor(x), y0 = floor(y), z0 = floor(z);
        float fx = fade(x - x0), fy = fade(y - y0), fz = fade(z - z0);
        float c000 = random3(x0, y0, z0);
        float c100 = random3(x0 + 1, y0, z0);
        float c010 = random3(x0, y0 + 1, z0);
        float c110 = random3(x0 + 1, y0 + 1, z0);
        float c001 = random3(x0, y0, z0 + 1);
        float c101 = random3(x0 + 1, y0, z0 + 1);
        float c011 = random3(x0, y0 + 1, z0 + 1);
        float c111 = random3(x0 + 1, y0 + 1, z0 + 1);
        float a = lerp(lerp(c000, c100, fx), lerp(c010, c110, fx), fy);
        float b = lerp(lerp(c001, c101, fx), lerp(c011, c111, fx), fy);
        return lerp(a, b, fz);
    }

    private float random3(int x, int y, int z) {
        long h = volumeSeed ^ (long) x * 0x9E3779B97F4A7C15L
                ^ (long) y * 0xC2B2AE3D27D4EB4FL
                ^ (long) z * 0x165667B19E3779F9L;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= h >>> 33;
        return (int) ((h >>> 40) & 0xFFFFFF) / (float) (1 << 24);
    }

    private static int floor(float value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }

    private static float fade(float t) {
        return t * t * t * (t * (t * 6f - 15f) + 10f);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : Math.min(1f, v);
    }

    private static float smoothstep(float edge0, float edge1, float value) {
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static int exposedFaces(boolean[] occupied, int x, int y, int z, int w, int layers) {
        int count = 0;
        if (!isOccupied(occupied, x, y + 1, z, w, layers)) count++;
        if (!isOccupied(occupied, x, y - 1, z, w, layers)) count++;
        if (!isOccupied(occupied, x + 1, y, z, w, layers)) count++;
        if (!isOccupied(occupied, x - 1, y, z, w, layers)) count++;
        if (!isOccupied(occupied, x, y, z + 1, w, layers)) count++;
        if (!isOccupied(occupied, x, y, z - 1, w, layers)) count++;
        return count;
    }

    private static boolean isOccupied(boolean[] occupied, int x, int y, int z, int w, int layers) {
        return y >= 0 && y < layers && occupied[index(x, y, z, w)];
    }

    private static int index(int x, int y, int z, int w) {
        return (y * w + z) * w + x;
    }

    private static final float[] EMPTY = new float[0];

    private static int push(float[] out, int quads,
                            float ax, float ay, float az,
                            float bx, float by, float bz,
                            float cx, float cy, float cz,
                            float dx, float dy, float dz,
                            float shade) {
        int o = quads * CloudEngine.FLOATS_PER_QUAD;
        out[o] = ax; out[o + 1] = ay; out[o + 2] = az;
        out[o + 3] = bx; out[o + 4] = by; out[o + 5] = bz;
        out[o + 6] = cx; out[o + 7] = cy; out[o + 8] = cz;
        out[o + 9] = dx; out[o + 10] = dy; out[o + 11] = dz;
        out[o + 12] = shade;
        return quads + 1;
    }
}
