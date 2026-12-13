package com.cloudscape.common;

import java.util.Arrays;

/**
 * Turns the cloud density field into exposed quads. The legacy builder keeps
 * its 2D column model; the 26.x builder samples a 3D cumulus field with a
 * vertical envelope, emits only exposed faces, greedily merges coplanar faces
 * per direction, and supports distance-based LOD voxel sizes.
 */
public final class CloudMesher {
    public static final int REGION_CELLS = 8;
    public static final int VOLUME_REGION_CELLS = 32;
    public static final float MAX_CLOUD_HEIGHT = 150f;

    /** Directional face shade tags (top 1.0, +/-X 0.85, +/-Z 0.75, bottom 0.65). */
    public static final float SHADE_TOP = 1.00f;
    public static final float SHADE_EAST = 0.855f;
    public static final float SHADE_WEST = 0.845f;
    public static final float SHADE_SOUTH = 0.755f;
    public static final float SHADE_NORTH = 0.745f;
    public static final float SHADE_BOTTOM = 0.65f;

    private static final float COVER_SCALE = 250f;
    private static final float COVER_START = 0.58f;
    private static final float COVER_END = 0.75f;
    /** Tiny tangent overlap on merged quads to prevent sub-pixel T-junction cracks. */
    private static final float EDGE_EPS = 0.002f;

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
     * Builds one legacy 2D-column region. (rx, rz) are region coordinates in pattern
     * space; (offX, offZ) are the integer wind offset in cells. Coordinates are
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
                                x0, y0, z0, x0, y0, z1, x1, y0, z1, x1, y0, z0, 0.65f);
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
                                x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 0.75f);
                    }
                    if (col[north] <= ly) {
                        quads = push(out, quads,
                                x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, 0.75f);
                    }
                }
            }
        }
        return quads == 0 ? EMPTY : Arrays.copyOf(out, quads * CloudEngine.FLOATS_PER_QUAD);
    }

    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s) {
        return buildVolumeRegion(rx, rz, offX, offZ, s, 1);
    }

    /**
     * Builds one 3D volumetric cloud tile at the given LOD step (1, 2, or 4).
     * Every LOD covers the same world-block footprint ({@code VOLUME_REGION_CELLS * cellSizeXZ}),
     * using larger cubes at higher LOD steps for distant tiles.
     */
    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s, int lodStep) {
        int step = lodStep <= 1 ? 1 : (lodStep == 2 ? 2 : 4);
        int baseXZ = Math.max(1, s.cellSizeXZ);
        int baseY = Math.max(1, s.cellSizeY);
        int n = Math.max(1, VOLUME_REGION_CELLS / step);
        int w = n + 2;
        float cs = baseXZ * (float) step;
        float cy = baseY * (float) step;
        int layers = (int) Math.ceil(MAX_CLOUD_HEIGHT / cy);
        boolean[] occupied = new boolean[w * w * layers];

        float originX = (rx * (long) VOLUME_REGION_CELLS + offX) * (float) baseXZ;
        float originZ = (rz * (long) VOLUME_REGION_CELLS + offZ) * (float) baseXZ;

        boolean anyOccupied = false;
        for (int z = -1; z <= n; z++) {
            float worldZ = originZ + (z + 0.5f) * cs;
            for (int x = -1; x <= n; x++) {
                float worldX = originX + (x + 0.5f) * cs;
                float cover = sampleCover(worldX, worldZ);
                float density = smoothstep(COVER_START, COVER_END, cover);
                if (density <= 0f) {
                    continue;
                }
                float height = 30f + 120f * density * density;
                int topLayer = Math.min(layers, (int) Math.ceil(height / cy));
                for (int y = 0; y < topLayer; y++) {
                    float worldY = s.baseY + (y + 0.5f) * cy;
                    if (volumeOccupied(worldX, worldY, worldZ, density, height, s)) {
                        occupied[index(x + 1, y, z + 1, w)] = true;
                        if (x >= 0 && x < n && z >= 0 && z < n) {
                            anyOccupied = true;
                        }
                    }
                }
            }
        }

        if (!anyOccupied) {
            return EMPTY;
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
        return quads == 0 ? EMPTY
                : (quads == faceCount ? out : Arrays.copyOf(out, quads * CloudEngine.FLOATS_PER_QUAD));
    }

    /**
     * Emits only exposed faces and greedily merges coplanar rectangles per face
     * direction. Span is capped so per-vertex distance fog stays smooth.
     */
    private static int emitGreedyFaces(boolean[] occupied, int n, int w, int layers,
                                       float cs, float cy, float baseY, float[] out) {
        int quads = 0;
        int maxSpanXZ = Math.max(4, Math.round(32f / cs));
        int maxSpanY = Math.max(4, Math.round(32f / cy));
        boolean[] maskXZ = new boolean[n * n];
        boolean[] maskSide = new boolean[n * layers];

        // +Y (top) and -Y (bottom) slices
        for (int dir = 0; dir < 2; dir++) {
            int dy = dir == 0 ? 1 : -1;
            float shade = dir == 0 ? SHADE_TOP : SHADE_BOTTOM;
            for (int y = 0; y < layers; y++) {
                boolean any = false;
                for (int z = 0; z < n; z++) {
                    int row = z * n;
                    for (int x = 0; x < n; x++) {
                        boolean exposed = occupied[index(x + 1, y, z + 1, w)]
                                && !isOccupied(occupied, x + 1, y + dy, z + 1, w, layers);
                        maskXZ[row + x] = exposed;
                        if (exposed) {
                            any = true;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeY = baseY + (dir == 0 ? (y + 1) * cy : y * cy);
                for (int z = 0; z < n; z++) {
                    for (int x = 0; x < n; x++) {
                        if (!maskXZ[z * n + x]) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && maskXZ[z * n + x + rw]) {
                            rw++;
                        }
                        int rh = 1;
                        growZ:
                        while (z + rh < n && rh < maxSpanXZ) {
                            int rRow = (z + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (!maskXZ[rRow + x + kx]) {
                                    break growZ;
                                }
                            }
                            rh++;
                        }
                        for (int dz = 0; dz < rh; dz++) {
                            int rRow = (z + dz) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                maskXZ[rRow + x + dx] = false;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rh) * cs + EDGE_EPS;
                        if (dir == 0) {
                            quads = push(out, quads,
                                    x0, planeY, z0, x1, planeY, z0,
                                    x1, planeY, z1, x0, planeY, z1, shade);
                        } else {
                            quads = push(out, quads,
                                    x0, planeY, z0, x0, planeY, z1,
                                    x1, planeY, z1, x1, planeY, z0, shade);
                        }
                    }
                }
            }
        }

        // +X (east) and -X (west) slices (u = z, v = y)
        for (int dir = 0; dir < 2; dir++) {
            int dx = dir == 0 ? 1 : -1;
            float shade = dir == 0 ? SHADE_EAST : SHADE_WEST;
            for (int x = 0; x < n; x++) {
                boolean any = false;
                for (int y = 0; y < layers; y++) {
                    int row = y * n;
                    for (int z = 0; z < n; z++) {
                        boolean exposed = occupied[index(x + 1, y, z + 1, w)]
                                && !isOccupied(occupied, x + 1 + dx, y, z + 1, w, layers);
                        maskSide[row + z] = exposed;
                        if (exposed) {
                            any = true;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeX = dir == 0 ? (x + 1) * cs : x * cs;
                for (int y = 0; y < layers; y++) {
                    for (int z = 0; z < n; z++) {
                        if (!maskSide[y * n + z]) {
                            continue;
                        }
                        int rw = 1;
                        while (z + rw < n && rw < maxSpanXZ && maskSide[y * n + z + rw]) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kz = 0; kz < rw; kz++) {
                                if (!maskSide[rRow + z + kz]) {
                                    break growY;
                                }
                            }
                            rh++;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dz = 0; dz < rw; dz++) {
                                maskSide[rRow + z + dz] = false;
                            }
                        }
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        if (dir == 0) {
                            quads = push(out, quads,
                                    planeX, y0, z0, planeX, y0, z1,
                                    planeX, y1, z1, planeX, y1, z0, shade);
                        } else {
                            quads = push(out, quads,
                                    planeX, y0, z0, planeX, y1, z0,
                                    planeX, y1, z1, planeX, y0, z1, shade);
                        }
                    }
                }
            }
        }

        // +Z (south) and -Z (north) slices (u = x, v = y)
        for (int dir = 0; dir < 2; dir++) {
            int dz = dir == 0 ? 1 : -1;
            float shade = dir == 0 ? SHADE_SOUTH : SHADE_NORTH;
            for (int z = 0; z < n; z++) {
                boolean any = false;
                for (int y = 0; y < layers; y++) {
                    int row = y * n;
                    for (int x = 0; x < n; x++) {
                        boolean exposed = occupied[index(x + 1, y, z + 1, w)]
                                && !isOccupied(occupied, x + 1, y, z + 1 + dz, w, layers);
                        maskSide[row + x] = exposed;
                        if (exposed) {
                            any = true;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeZ = dir == 0 ? (z + 1) * cs : z * cs;
                for (int y = 0; y < layers; y++) {
                    for (int x = 0; x < n; x++) {
                        if (!maskSide[y * n + x]) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && maskSide[y * n + x + rw]) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (!maskSide[rRow + x + kx]) {
                                    break growY;
                                }
                            }
                            rh++;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                maskSide[rRow + x + dx] = false;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        if (dir == 0) {
                            quads = push(out, quads,
                                    x0, y0, planeZ, x1, y0, planeZ,
                                    x1, y1, planeZ, x0, y1, planeZ, shade);
                        } else {
                            quads = push(out, quads,
                                    x0, y0, planeZ, x0, y1, planeZ,
                                    x1, y1, planeZ, x1, y0, planeZ, shade);
                        }
                    }
                }
            }
        }

        return quads;
    }

    /** Estimates percentage of sky columns occupied by clouds over a 1536x1536 area. */
    public float measureSkyCoverPercent(CloudSettings s) {
        int layers = volumeLayerCount(s);
        float cy = Math.max(1, s.cellSizeY);
        int total = 0;
        int covered = 0;
        for (int gz = -24; gz < 24; gz++) {
            float worldZ = (gz + 0.5f) * 32f;
            for (int gx = -24; gx < 24; gx++) {
                float worldX = (gx + 0.5f) * 32f;
                total++;
                float density = smoothstep(COVER_START, COVER_END, sampleCover(worldX, worldZ));
                if (density <= 0f) {
                    continue;
                }
                float height = 30f + 120f * density * density;
                int topLayer = Math.min(layers, (int) Math.ceil(height / cy));
                for (int y = 0; y < topLayer; y++) {
                    float worldY = s.baseY + (y + 0.5f) * cy;
                    if (volumeOccupied(worldX, worldY, worldZ, density, height, s)) {
                        covered++;
                        break;
                    }
                }
            }
        }
        return total == 0 ? 0f : (covered * 100f / total);
    }

    public String debugCrossSection(CloudSettings s) {
        int layers = volumeLayerCount(s);
        float cs = Math.max(1, s.cellSizeXZ);
        float cy = Math.max(1, s.cellSizeY);
        int centerX = 0, centerZ = 0;
        float bestCoverage = 0f;
        for (int z = -128; z <= 128; z += 4) {
            for (int x = -128; x <= 128; x += 4) {
                float cover = sampleCover((x + 0.5f) * cs, (z + 0.5f) * cs);
                float density = smoothstep(COVER_START, COVER_END, cover);
                if (density > bestCoverage) {
                    bestCoverage = density;
                    centerX = x;
                    centerZ = z;
                }
            }
        }

        StringBuilder section = new StringBuilder();
        section.append(String.format("3D cloud density section (baseY=%d, skyCover=%.1f%%, z=%.0f, peak=%.2f)\n",
                s.baseY, measureSkyCoverPercent(s), centerZ * cs, bestCoverage));
        for (int y = layers - 1; y >= 0; y--) {
            section.append(String.format("%02d ", y));
            for (int x = centerX - 24; x <= centerX + 24; x++) {
                float worldX = (x + 0.5f) * cs;
                float worldY = s.baseY + (y + 0.5f) * cy;
                float worldZ = (centerZ + 0.5f) * cs;
                float cover = sampleCover(worldX, worldZ);
                float density = smoothstep(COVER_START, COVER_END, cover);
                float height = 30f + 120f * density * density;
                section.append(volumeOccupied(worldX, worldY, worldZ, density, height, s) ? '#' : ' ');
            }
            section.append('\n');
        }
        return section.toString();
    }

    private float sampleCover(float worldX, float worldZ) {
        float raw = fractal2(worldX / COVER_SCALE, worldZ / COVER_SCALE);
        float main = clamp01(0.5f + (raw - 0.5f) * 2.35f + 0.015f);
        float puffNoise = valueNoise2(worldX / 92f + 17.3f, worldZ / 92f - 29.7f);
        float puff = clamp01((puffNoise - 0.68f) * 2.5f) * 0.68f;
        return Math.max(main, puff);
    }

    private boolean volumeOccupied(float x, float y, float z,
                                   float density, float height, CloudSettings s) {
        if (density <= 0f) {
            return false;
        }

        float h = (y - s.baseY) / height;
        if (h < 0f || h > 1f) {
            return false;
        }

        // Cumulus dome: softly rounded lower shoulder and narrowing upper turret.
        float baseFactor = 0.72f + 0.28f * smoothstep(0f, 0.12f, h);
        float topTaper = (1f - h) * (1f + 0.20f * h);
        float envelope = density * topTaper * baseFactor;

        // 3D macro billows plus a smaller high-frequency octave for bumpy edges.
        float billow = fractal3(x / 56f, y / 40f, z / 56f);
        float bump = valueNoise3(x / 16f + 11.7f, y / 14f + 5.3f, z / 16f - 19.1f);
        return envelope + 0.95f * (billow - 0.5f) + 0.26f * (bump - 0.5f) > 0.32f;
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
        for (int octave = 0; octave < 4; octave++) {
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
