package com.cloudscape.common;

import java.util.Arrays;

/**
 * Turns the cloud density field into exposed quads. The legacy builder keeps
 * its 2D column model; the 26.x builder places separate cloud clusters on a
 * world-space jittered grid, builds each cluster from 8-20 overlapping
 * ellipsoids (large near the flat base, smaller stacked on top and sides) plus
 * tiny detached puffs with ~25% 3D noise radius distortion, computes 3-level
 * neighbour-count ambient occlusion, and greedily merges coplanar faces per
 * direction and AO level.
 */
public final class CloudMesher {
    public static final int REGION_CELLS = 8;
    public static final int VOLUME_REGION_CELLS = 64;
    public static final float MAX_CLOUD_HEIGHT = 280f;

    /** Face direction indices: 0=+Y, 1=-Y, 2=+X, 3=-X, 4=+Z, 5=-Z. */
    public static final int FACE_TOP = 0;
    public static final int FACE_BOTTOM = 1;
    public static final int FACE_EAST = 2;
    public static final int FACE_WEST = 3;
    public static final int FACE_SOUTH = 4;
    public static final int FACE_NORTH = 5;
    public static final int FACE_COUNT = 6;
    /** Neighbour-count ambient occlusion tiers: 0=open, 1=crease, 2=crevice. */
    public static final int AO_LEVELS = 3;
    public static final int SHADE_LUT_SIZE = FACE_COUNT * AO_LEVELS;

    /** Edge puff opacity (~70%) and main cloud core opacity (100%). */
    public static final float CORE_OPACITY = 1.00f;
    public static final float EDGE_OPACITY = 0.70f;

    /** Legacy directional face shade tags kept for reference compatibility. */
    public static final float SHADE_TOP = 1.00f;
    public static final float SHADE_EAST = 0.855f;
    public static final float SHADE_WEST = 0.845f;
    public static final float SHADE_SOUTH = 0.755f;
    public static final float SHADE_NORTH = 0.745f;
    public static final float SHADE_BOTTOM = 0.65f;

    /** World-space spacing of the jittered cloud-cluster grid (in blocks). */
    private static final float CLUSTER_GRID = 148f;
    /**
     * Strict upper bound on how far any ellipsoid or detached puff (including +30%
     * noise margin) can extend from its cluster center, ensuring no ellipsoid is
     * ever clipped at a region border.
     */
    private static final float MAX_CLUSTER_REACH = 145f;
    /** Maximum radius multiplier from 3D bump noise (max ~1.36, padded to 1.38). */
    private static final float MAX_NOISE_SCALE = 1.38f;
    private static final float MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
    /** Squared normalized radius guaranteed inside any ellipsoid even at minimum noise shrink. */
    private static final float MIN_NOISE_SCALE_SQ = 0.40f;
    /** Tiny tangent overlap on merged quads to prevent sub-pixel T-junction cracks. */
    private static final float EDGE_EPS = 0.002f;

    /** 6-step sun raymarch distances (in blocks) and step integration weights for internal lump depth. */
    private static final float[] RAY_DIST = {3f, 7f, 13f, 22f, 34f, 50f};
    private static final float[] RAY_WEIGHT = {0.36f, 0.40f, 0.42f, 0.46f, 0.50f, 0.54f};
    private static final float SUN_MARCH_REACH = 54f;
    private static final float SUN_EXTINCTION_K = 1.20f;
    /** Max bilinear deviation allowed when merging adjacent coplanar quads. */
    private static final float MERGE_LIGHT_TOL = 0.022f;

    private final Noise2D noise = new Noise2D(0x5CA1E5L);
    private long volumeSeed = 0x5CA1E5L;

    /** Reusable per-mesher primitive buffers for ellipsoids overlapping the current tile. */
    private float[] ellEx = new float[256];
    private float[] ellEy = new float[256];
    private float[] ellEz = new float[256];
    private float[] ellRx = new float[256];
    private float[] ellRy = new float[256];
    private float[] ellRz = new float[256];
    private float[] ellInvRx = new float[256];
    private float[] ellInvRy = new float[256];
    private float[] ellInvRz = new float[256];
    private boolean[] ellIsPuff = new boolean[256];
    private int ellCount;
    private int[] colElls = new int[64];
    private int colEllCount;

    /** Transient local lump shading value produced by {@link #evaluatePoint}. */
    private float lastLumpShade;

    /** Reusable thread-local buffers for volumetric occupancy, per-lump shading, and slice AO. */
    private byte[] occBuf = new byte[0];
    private float[] lumpShadeBuf = new float[0];
    private float[] rawLightBuf = new float[0];
    private byte[] sliceMaskBuf = new byte[0];
    private float[] sliceCornersBuf = new float[0];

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
                        quads = pushLegacy(out, quads,
                                x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1, 1.00f);
                    }
                    if (ly == 0) { // bottom, never covered
                        quads = pushLegacy(out, quads,
                                x0, y0, z0, x0, y0, z1, x1, y0, z1, x1, y0, z0, 0.65f);
                    }
                    if (col[east] <= ly) {
                        quads = pushLegacy(out, quads,
                                x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0, 0.85f);
                    }
                    if (col[west] <= ly) {
                        quads = pushLegacy(out, quads,
                                x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1, 0.85f);
                    }
                    if (col[south] <= ly) {
                        quads = pushLegacy(out, quads,
                                x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, 0.75f);
                    }
                    if (col[north] <= ly) {
                        quads = pushLegacy(out, quads,
                                x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, 0.75f);
                    }
                }
            }
        }
        return quads == 0 ? EMPTY : Arrays.copyOf(out, quads * CloudEngine.FLOATS_PER_QUAD);
    }

    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s) {
        return buildVolumeRegion(rx, rz, offX, offZ, s, 1, 0f, 1f, 0.08f);
    }

    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s, int lodStep) {
        return buildVolumeRegion(rx, rz, offX, offZ, s, lodStep, 0f, 1f, 0.08f);
    }

    /**
     * Builds one 3D volumetric cloud tile at the given LOD step (1, 2, 4, or 8) with
     * tall narrow multi-peak towers & small fair-weather clouds, sculpted lumpy
     * undersides, ~30% cauliflower sub-lumps, 1-2 cube bumps, surface-only deep
     * hollow + rim lighting, and irregular 5-20 cube detached puff clumps.
     */
    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s,
                                     int lodStep, float sunX, float sunY, float sunZ) {
        int step = lodStep <= 1 ? 1 : (lodStep <= 2 ? 2 : (lodStep <= 4 ? 4 : 8));
        int baseXZ = Math.max(1, s.cellSizeXZ);
        int baseYStep = Math.max(1, s.cellSizeY);
        int n = Math.max(1, VOLUME_REGION_CELLS / step);
        // 1-voxel halo around tile supports all 26-neighbor AO & 6-neighbor orphan checks cleanly.
        int pad = 1;
        int w = n + pad * 2;
        float cs = baseXZ * (float) step;
        float cy = baseYStep * (float) step;
        int layers = (int) Math.ceil(MAX_CLOUD_HEIGHT / cy);

        float originX = (rx * (long) VOLUME_REGION_CELLS + offX) * (float) baseXZ;
        float originZ = (rz * (long) VOLUME_REGION_CELLS + offZ) * (float) baseXZ;
        float baseY = s.baseY;
        float gridBottomY = baseY - 12f;

        float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
        if (sunLen < 1e-4f) {
            sunX = 0f;
            sunY = 1f;
            sunZ = 0.08f;
            sunLen = (float) Math.sqrt(sunY * sunY + sunZ * sunZ);
        }
        float sx = sunX / sunLen;
        float sy = sunY / sunLen;
        float sz = sunZ / sunLen;

        gatherEllipsoids(originX - pad * cs, originX + (n + pad) * cs,
                originZ - pad * cs, originZ + (n + pad) * cs, baseY, step);
        if (ellCount == 0) {
            return EMPTY;
        }

        int occSize = w * w * layers;
        if (occBuf.length < occSize) {
            occBuf = new byte[occSize];
            lumpShadeBuf = new float[occSize];
            rawLightBuf = new float[occSize];
        } else {
            Arrays.fill(occBuf, 0, occSize, (byte) 0);
        }

        boolean anyOccupied = false;
        for (int z = -pad; z < n + pad; z++) {
            float worldZ = originZ + (z + 0.5f) * cs;
            int gz = z + pad;
            for (int x = -pad; x < n + pad; x++) {
                float worldX = originX + (x + 0.5f) * cs;
                int gx = x + pad;

                colEllCount = 0;
                float minY = Float.MAX_VALUE;
                float maxY = -Float.MAX_VALUE;
                for (int i = 0; i < ellCount; i++) {
                    float dx = (worldX - ellEx[i]) * ellInvRx[i];
                    float dz = (worldZ - ellEz[i]) * ellInvRz[i];
                    if (dx * dx + dz * dz <= MAX_NOISE_SCALE_SQ) {
                        if (colEllCount == colElls.length) {
                            colElls = Arrays.copyOf(colElls, colElls.length * 2);
                        }
                        colElls[colEllCount++] = i;
                        float top = ellEy[i] + ellRy[i] * MAX_NOISE_SCALE;
                        float bot = ellEy[i] - ellRy[i] * MAX_NOISE_SCALE;
                        if (top > maxY) maxY = top;
                        if (bot < minY) minY = bot;
                    }
                }
                if (colEllCount == 0 || maxY < gridBottomY) {
                    continue;
                }

                float localFloor = undersideFloor(worldX, worldZ, baseY);
                float colMinY = Math.max(localFloor, minY);
                if (maxY < colMinY) {
                    continue;
                }

                int startLayer = Math.max(0, (int) Math.floor((colMinY - gridBottomY) / cy));
                int topLayer = Math.min(layers, (int) Math.ceil((maxY - gridBottomY) / cy));
                for (int y = startLayer; y < topLayer; y++) {
                    float worldY = gridBottomY + (y + 0.5f) * cy;
                    byte kind = evaluateColumnPoint(worldX, worldY, worldZ, localFloor, sx, sy, sz);
                    if (kind != 0) {
                        int idx = index(gx, y, gz, w);
                        occBuf[idx] = kind;
                        lumpShadeBuf[idx] = lastLumpShade;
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

        // Remove isolated 1-cube specks deterministically within the tile interior so puffs stay 5-20 cube clumps.
        for (int y = 0; y < layers; y++) {
            for (int z = 0; z < n; z++) {
                int gz = z + pad;
                for (int x = 0; x < n; x++) {
                    int gx = x + pad;
                    int idx = index(gx, y, gz, w);
                    if (occBuf[idx] != 0 && !hasAnyNeighbor6(occBuf, gx, y, gz, w, layers)) {
                        occBuf[idx] = 0;
                    }
                }
            }
        }

        // Gather sun-side occluders so cluster shadows cross tile borders seamlessly.
        float rayMinX = originX - pad * cs + Math.min(0f, sx * SUN_MARCH_REACH);
        float rayMaxX = originX + (n + pad) * cs + Math.max(0f, sx * SUN_MARCH_REACH);
        float rayMinZ = originZ - pad * cs + Math.min(0f, sz * SUN_MARCH_REACH);
        float rayMaxZ = originZ + (n + pad) * cs + Math.max(0f, sz * SUN_MARCH_REACH);
        gatherEllipsoids(rayMinX, rayMaxX, rayMinZ, rayMaxZ, baseY, step);

        // Compute sun-march + rim + hollow depth ONLY on exposed surface voxels for huge speedup.
        int faceCount = 0;
        for (int y = 0; y < layers; y++) {
            float worldY = gridBottomY + (y + 0.5f) * cy;
            for (int z = 0; z < n; z++) {
                int gz = z + pad;
                float worldZ = originZ + (z + 0.5f) * cs;
                for (int x = 0; x < n; x++) {
                    int gx = x + pad;
                    int idx = index(gx, y, gz, w);
                    if (occBuf[idx] == 0) {
                        continue;
                    }
                    int ef = exposedFaces(occBuf, gx, y, gz, w, layers);
                    if (ef == 0) {
                        continue;
                    }
                    faceCount += ef;
                    float worldX = originX + (x + 0.5f) * cs;
                    float sunLight = marchSunTransmittance(worldX, worldY, worldZ, sx, sy, sz, gridBottomY);
                    float lump = lumpShadeBuf[idx];
                    boolean skyRim = !isOccupied(occBuf, gx, y + 1, gz, w, layers)
                            || (y + 2 < layers && !isOccupied(occBuf, gx, y + 2, gz, w, layers));
                    boolean sideRim = !isOccupied(occBuf, gx + 1, y, gz, w, layers)
                            || !isOccupied(occBuf, gx - 1, y, gz, w, layers)
                            || !isOccupied(occBuf, gx, y, gz + 1, w, layers)
                            || !isOccupied(occBuf, gx, y, gz - 1, w, layers);
                    float rimBoost = (skyRim ? 0.18f : (sideRim ? 0.11f * sunLight : 0f)) * clamp01(lump * 1.15f);
                    if (worldY <= baseY + 10f && !isOccupied(occBuf, gx, y - 1, gz, w, layers)) {
                        rimBoost *= 0.25f;
                    }
                    rawLightBuf[idx] = clamp01(0.05f + 0.54f * sunLight * (0.26f + 0.74f * lump)
                            + 0.36f * lump + rimBoost);
                }
            }
        }

        if (faceCount == 0) {
            return EMPTY;
        }

        float[] out = new float[faceCount * CloudEngine.VOLUME_FLOATS_PER_QUAD];
        int quads = emitGreedyVolumeFaces(occBuf, rawLightBuf, n, pad, w, layers, cs, cy, gridBottomY, out);
        return quads == 0 ? EMPTY
                : (quads == faceCount ? out : Arrays.copyOf(out, quads * CloudEngine.VOLUME_FLOATS_PER_QUAD));
    }

    /**
     * Marches 6 steps toward the sun through continuous ellipsoid density to cast
     * soft macro shadows across overlapping cloud lobes.
     */
    private float marchSunTransmittance(float wx, float wy, float wz,
                                        float sx, float sy, float sz, float baseY) {
        float filled = 0f;
        for (int s = 0; s < RAY_DIST.length; s++) {
            float d = RAY_DIST[s];
            float px = wx + sx * d;
            float py = wy + sy * d;
            float pz = wz + sz * d;
            if (py < baseY) {
                continue;
            }
            float minD2 = 100f;
            for (int i = 0; i < ellCount; i++) {
                float dx = (px - ellEx[i]) * ellInvRx[i];
                float dy = (py - ellEy[i]) * ellInvRy[i];
                float dz = (pz - ellEz[i]) * ellInvRz[i];
                float d2 = dx * dx + dy * dy + dz * dz;
                if (d2 < minD2) {
                    minD2 = d2;
                }
            }
            if (minD2 < 1.35f) {
                float rho = smoothstep(1.16f, 0.48f, (float) Math.sqrt(minD2));
                filled += rho * RAY_WEIGHT[s];
            }
        }
        return (float) Math.exp(-SUN_EXTINCTION_K * filled);
    }

    /**
     * Computes crisp Minecraft-style 4-corner Ambient Occlusion for a face corner where
     * cauliflower lumps meet (without blurring lights across unrelated neighbors).
     */
    private static float faceCornerAO(byte[] occupied, int ax, int ay, int az,
                                      int u1x, int u1y, int u1z,
                                      int u2x, int u2y, int u2z,
                                      int w, int layers) {
        boolean s1 = isOccupied(occupied, ax + u1x, ay + u1y, az + u1z, w, layers);
        boolean s2 = isOccupied(occupied, ax + u2x, ay + u2y, az + u2z, w, layers);
        if (s1 && s2) {
            return 0.58f;
        }
        boolean diag = isOccupied(occupied, ax + u1x + u2x, ay + u1y + u2y, az + u1z + u2z, w, layers);
        int occ = (s1 ? 1 : 0) + (s2 ? 1 : 0) + (diag ? 1 : 0);
        return 1.0f - occ * 0.14f;
    }

    /**
     * Emits exposed faces with per-voxel lump light + crisp crevice corner AO,
     * keeping main cauliflower bumps 100% opaque core while small detached puffs
     * render at ~70% opacity, and greedily merges compatible coplanar runs.
     */
    private int emitGreedyVolumeFaces(byte[] occupied, float[] voxelLight,
                                      int n, int pad, int w, int layers,
                                      float cs, float cy, float baseY, float[] out) {
        int quads = 0;
        int maxSpanXZ = Math.max(4, Math.round(32f / cs));
        int maxSpanY = Math.max(4, Math.round(32f / cy));
        int sliceCells = Math.max(n * n, n * layers);
        if (sliceMaskBuf.length < sliceCells) {
            sliceMaskBuf = new byte[sliceCells];
            sliceCornersBuf = new float[sliceCells * 4];
        }
        byte[] mask = sliceMaskBuf;
        float[] corners = sliceCornersBuf;

        // +Y (top, face 0) and -Y (bottom, face 1)
        for (int dir = 0; dir < 2; dir++) {
            int dy = dir == 0 ? 1 : -1;
            int faceIdx = dir == 0 ? FACE_TOP : FACE_BOTTOM;
            for (int y = 0; y < layers; y++) {
                boolean any = false;
                int ny = y + dy;
                int cyPlane = dir == 0 ? y + 1 : y;
                for (int z = 0; z < n; z++) {
                    int row = z * n;
                    int gz = z + pad;
                    for (int x = 0; x < n; x++) {
                        int gx = x + pad;
                        int vIdx = index(gx, y, gz, w);
                        byte kind = occupied[vIdx];
                        int cell = row + x;
                        if (kind != 0 && !isOccupied(occupied, gx, ny, gz, w, layers)) {
                            mask[cell] = (byte) (kind == 1 ? 2 : 1);
                            float l = voxelLight[vIdx];
                            int cBase = cell * 4;
                            corners[cBase]     = clamp01(l * faceCornerAO(occupied, gx, ny, gz, -1, 0, 0, 0, 0, -1, w, layers));
                            corners[cBase + 1] = clamp01(l * faceCornerAO(occupied, gx, ny, gz,  1, 0, 0, 0, 0, -1, w, layers));
                            corners[cBase + 2] = clamp01(l * faceCornerAO(occupied, gx, ny, gz,  1, 0, 0, 0, 0,  1, w, layers));
                            corners[cBase + 3] = clamp01(l * faceCornerAO(occupied, gx, ny, gz, -1, 0, 0, 0, 0,  1, w, layers));
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeY = baseY + cyPlane * cy;
                for (int z = 0; z < n; z++) {
                    for (int x = 0; x < n; x++) {
                        int startCell = z * n + x;
                        byte val = mask[startCell];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && mask[z * n + x + rw] == val
                                && canMergeSlice(corners, n, x, z, rw + 1, 1)) {
                            rw++;
                        }
                        int rh = 1;
                        growZ:
                        while (z + rh < n && rh < maxSpanXZ) {
                            int rRow = (z + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (mask[rRow + x + kx] != val) {
                                    break growZ;
                                }
                            }
                            if (!canMergeSlice(corners, n, x, z, rw, rh + 1)) {
                                break growZ;
                            }
                            rh++;
                        }
                        for (int dz = 0; dz < rh; dz++) {
                            int rRow = (z + dz) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                mask[rRow + x + dx] = 0;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rh) * cs + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = corners[(z * n + x) * 4];
                        float l10 = corners[(z * n + x + rw - 1) * 4 + 1];
                        float l11 = corners[((z + rh - 1) * n + x + rw - 1) * 4 + 2];
                        float l01 = corners[((z + rh - 1) * n + x) * 4 + 3];
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    x0, planeY, z0, x1, planeY, z0,
                                    x1, planeY, z1, x0, planeY, z1,
                                    faceIdx, opacity, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    x0, planeY, z0, x0, planeY, z1,
                                    x1, planeY, z1, x1, planeY, z0,
                                    faceIdx, opacity, l00, l01, l11, l10);
                        }
                    }
                }
            }
        }

        // +X (east, face 2) and -X (west, face 3) slices (u = z, v = y)
        for (int dir = 0; dir < 2; dir++) {
            int dxOff = dir == 0 ? 1 : -1;
            int faceIdx = dir == 0 ? FACE_EAST : FACE_WEST;
            for (int x = 0; x < n; x++) {
                boolean any = false;
                int gx = x + pad;
                int nx = gx + dxOff;
                int cxPlane = dir == 0 ? x + 1 : x;
                for (int y = 0; y < layers; y++) {
                    int row = y * n;
                    for (int z = 0; z < n; z++) {
                        int gz = z + pad;
                        int vIdx = index(gx, y, gz, w);
                        byte kind = occupied[vIdx];
                        int cell = row + z;
                        if (kind != 0 && !isOccupied(occupied, nx, y, gz, w, layers)) {
                            mask[cell] = (byte) (kind == 1 ? 2 : 1);
                            float l = voxelLight[vIdx];
                            int cBase = cell * 4;
                            corners[cBase]     = clamp01(l * faceCornerAO(occupied, nx, y, gz, 0, 0, -1, 0, -1, 0, w, layers));
                            corners[cBase + 1] = clamp01(l * faceCornerAO(occupied, nx, y, gz, 0, 0,  1, 0, -1, 0, w, layers));
                            corners[cBase + 2] = clamp01(l * faceCornerAO(occupied, nx, y, gz, 0, 0,  1, 0,  1, 0, w, layers));
                            corners[cBase + 3] = clamp01(l * faceCornerAO(occupied, nx, y, gz, 0, 0, -1, 0,  1, 0, w, layers));
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeX = cxPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int z = 0; z < n; z++) {
                        byte val = mask[y * n + z];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (z + rw < n && rw < maxSpanXZ && mask[y * n + z + rw] == val
                                && canMergeSlice(corners, n, z, y, rw + 1, 1)) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kz = 0; kz < rw; kz++) {
                                if (mask[rRow + z + kz] != val) {
                                    break growY;
                                }
                            }
                            if (!canMergeSlice(corners, n, z, y, rw, rh + 1)) {
                                break growY;
                            }
                            rh++;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dz = 0; dz < rw; dz++) {
                                mask[rRow + z + dz] = 0;
                            }
                        }
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = corners[(y * n + z) * 4];
                        float l10 = corners[(y * n + z + rw - 1) * 4 + 1];
                        float l11 = corners[((y + rh - 1) * n + z + rw - 1) * 4 + 2];
                        float l01 = corners[((y + rh - 1) * n + z) * 4 + 3];
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    planeX, y0, z0, planeX, y0, z1,
                                    planeX, y1, z1, planeX, y1, z0,
                                    faceIdx, opacity, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    planeX, y0, z0, planeX, y1, z0,
                                    planeX, y1, z1, planeX, y0, z1,
                                    faceIdx, opacity, l00, l01, l11, l10);
                        }
                    }
                }
            }
        }

        // +Z (south, face 4) and -Z (north, face 5) slices (u = x, v = y)
        for (int dir = 0; dir < 2; dir++) {
            int dzOff = dir == 0 ? 1 : -1;
            int faceIdx = dir == 0 ? FACE_SOUTH : FACE_NORTH;
            for (int z = 0; z < n; z++) {
                boolean any = false;
                int gz = z + pad;
                int nz = gz + dzOff;
                int czPlane = dir == 0 ? z + 1 : z;
                for (int y = 0; y < layers; y++) {
                    int row = y * n;
                    for (int x = 0; x < n; x++) {
                        int gx = x + pad;
                        int vIdx = index(gx, y, gz, w);
                        byte kind = occupied[vIdx];
                        int cell = row + x;
                        if (kind != 0 && !isOccupied(occupied, gx, y, nz, w, layers)) {
                            mask[cell] = (byte) (kind == 1 ? 2 : 1);
                            float l = voxelLight[vIdx];
                            int cBase = cell * 4;
                            corners[cBase]     = clamp01(l * faceCornerAO(occupied, gx, y, nz, -1, 0, 0, 0, -1, 0, w, layers));
                            corners[cBase + 1] = clamp01(l * faceCornerAO(occupied, gx, y, nz,  1, 0, 0, 0, -1, 0, w, layers));
                            corners[cBase + 2] = clamp01(l * faceCornerAO(occupied, gx, y, nz,  1, 0, 0, 0,  1, 0, w, layers));
                            corners[cBase + 3] = clamp01(l * faceCornerAO(occupied, gx, y, nz, -1, 0, 0, 0,  1, 0, w, layers));
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeZ = czPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int x = 0; x < n; x++) {
                        byte val = mask[y * n + x];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && mask[y * n + x + rw] == val
                                && canMergeSlice(corners, n, x, y, rw + 1, 1)) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (mask[rRow + x + kx] != val) {
                                    break growY;
                                }
                            }
                            if (!canMergeSlice(corners, n, x, y, rw, rh + 1)) {
                                break growY;
                            }
                            rh++;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                mask[rRow + x + dx] = 0;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = corners[(y * n + x) * 4];
                        float l10 = corners[(y * n + x + rw - 1) * 4 + 1];
                        float l11 = corners[((y + rh - 1) * n + x + rw - 1) * 4 + 2];
                        float l01 = corners[((y + rh - 1) * n + x) * 4 + 3];
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    x0, y0, planeZ, x1, y0, planeZ,
                                    x1, y1, planeZ, x0, y1, planeZ,
                                    faceIdx, opacity, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    x0, y0, planeZ, x0, y1, planeZ,
                                    x1, y1, planeZ, x1, y0, planeZ,
                                    faceIdx, opacity, l00, l01, l11, l10);
                        }
                    }
                }
            }
        }

        return quads;
    }

    private static boolean canMergeSlice(float[] corners, int stride, int u, int v, int rw, int rh) {
        float c00 = corners[(v * stride + u) * 4];
        float c10 = corners[(v * stride + u + rw - 1) * 4 + 1];
        float c11 = corners[((v + rh - 1) * stride + u + rw - 1) * 4 + 2];
        float c01 = corners[((v + rh - 1) * stride + u) * 4 + 3];
        for (int dv = 0; dv < rh; dv++) {
            float tv0 = dv / (float) rh;
            float tv1 = (dv + 1) / (float) rh;
            int row = (v + dv) * stride;
            for (int du = 0; du < rw; du++) {
                float tu0 = du / (float) rw;
                float tu1 = (du + 1) / (float) rw;
                int base = (row + u + du) * 4;
                if (Math.abs(corners[base]     - bilerp(c00, c10, c11, c01, tu0, tv0)) > MERGE_LIGHT_TOL) return false;
                if (Math.abs(corners[base + 1] - bilerp(c00, c10, c11, c01, tu1, tv0)) > MERGE_LIGHT_TOL) return false;
                if (Math.abs(corners[base + 2] - bilerp(c00, c10, c11, c01, tu1, tv1)) > MERGE_LIGHT_TOL) return false;
                if (Math.abs(corners[base + 3] - bilerp(c00, c10, c11, c01, tu0, tv1)) > MERGE_LIGHT_TOL) return false;
            }
        }
        return true;
    }

    private static float bilerp(float c00, float c10, float c11, float c01, float u, float v) {
        return lerp(lerp(c00, c10, u), lerp(c01, c11, u), v);
    }

    /** Estimates percentage of sky columns occupied by clouds over a 1536x1536 area. */
    public float measureSkyCoverPercent(CloudSettings s) {
        int layers = volumeLayerCount(s);
        float cy = Math.max(1, s.cellSizeY);
        float baseY = s.baseY;
        gatherEllipsoids(-768f, 768f, -768f, 768f, baseY, 1);

        int total = 0;
        int covered = 0;
        for (int gz = -24; gz < 24; gz++) {
            float worldZ = (gz + 0.5f) * 32f;
            for (int gx = -24; gx < 24; gx++) {
                float worldX = (gx + 0.5f) * 32f;
                total++;
                for (int y = 0; y < layers; y++) {
                    float worldY = baseY + (y + 0.5f) * cy;
                    if (isPointInsideEllipsoids(worldX, worldY, worldZ, baseY)) {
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
        float baseY = s.baseY;
        float skyCover = measureSkyCoverPercent(s);

        gatherEllipsoids(-320f, 320f, -320f, 320f, baseY, 1);
        float centerX = 0f;
        float centerZ = 0f;
        float highestEy = -1f;
        for (int i = 0; i < ellCount; i++) {
            if (ellEy[i] > highestEy) {
                highestEy = ellEy[i];
                centerX = ellEx[i];
                centerZ = ellEz[i];
            }
        }

        StringBuilder section = new StringBuilder();
        section.append(String.format("3D ellipsoid cloud section (baseY=%d, skyCover=%.1f%%, center=%.0f,%.0f)\n",
                s.baseY, skyCover, centerX, centerZ));
        for (int y = layers - 1; y >= 0; y--) {
            float worldY = baseY + (y + 0.5f) * cy;
            section.append(String.format("%02d ", y));
            for (int dx = -28; dx <= 28; dx++) {
                float worldX = centerX + dx * cs;
                section.append(isPointInsideEllipsoids(worldX, worldY, centerZ, baseY) ? '#' : ' ');
            }
            section.append('\n');
        }
        return section.toString();
    }

    /**
     * Collects all ellipsoids, ~30% cauliflower sub-lumps (at near LOD), and scattered
     * small detached puffs from every jittered-grid cluster overlapping the box.
     */
    private void gatherEllipsoids(float minX, float maxX, float minZ, float maxZ, float baseY, int step) {
        ellCount = 0;
        int gx0 = floor((minX - MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gx1 = floor((maxX + MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gz0 = floor((minZ - MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gz1 = floor((maxZ + MAX_CLUSTER_REACH) / CLUSTER_GRID);

        for (int gz = gz0; gz <= gz1; gz++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                emitClusterEllipsoids(gx, gz, baseY, minX, maxX, minZ, maxZ, step);
            }
        }
    }

    /**
     * Deterministically generates one cloud cluster for jittered grid cell (gx, gz):
     * - 36% Tall narrow multi-peak towers (~1.5-2x height with 2-4 tapering pointed spires)
     * - 36% Medium cumulus
     * - 28% Small compact clouds
     * Plus ~30% cauliflower sub-lumps (including underside relief), and 4-6 irregular
     * 5-20 cube detached puff clumps near the parent cloud.
     */
    private void emitClusterEllipsoids(int gx, int gz, float baseY,
                                       float boxMinX, float boxMaxX,
                                       float boxMinZ, float boxMaxZ,
                                       int step) {
        int seq = 1;
        // Random skips for wide blue gaps (~28% of grid cells skipped).
        if (random3(gx, seq++, gz) < 0.28f) {
            if (step >= 8) {
                int hCount = 1 + (int) (random3(gx, seq++, gz) * 2f);
                for (int i = 0; i < hCount; i++) {
                    float hx = (gx + 0.18f + 0.64f * random3(gx, seq++, gz)) * CLUSTER_GRID;
                    float hz = (gz + 0.18f + 0.64f * random3(gx, seq++, gz)) * CLUSTER_GRID;
                    float rx = lerp(18f, 30f, random3(gx, seq++, gz));
                    float rz = lerp(18f, 30f, random3(gx, seq++, gz));
                    float ry = lerp(11f, 18f, random3(gx, seq++, gz));
                    float hy = baseY + lerp(8f, 20f, random3(gx, seq++, gz));
                    addEllipsoid(hx, hy, hz, rx, ry, rz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
                }
            }
            return;
        }

        float cx = (gx + 0.15f + 0.70f * random3(gx, seq++, gz)) * CLUSTER_GRID;
        float cz = (gz + 0.15f + 0.70f * random3(gx, seq++, gz)) * CLUSTER_GRID;

        if (cx + MAX_CLUSTER_REACH < boxMinX || cx - MAX_CLUSTER_REACH > boxMaxX
                || cz + MAX_CLUSTER_REACH < boxMinZ || cz - MAX_CLUSTER_REACH > boxMaxZ) {
            return;
        }

        float typeRoll = random3(gx, seq++, gz);
        boolean isTower = typeRoll < 0.36f;
        boolean isMedium = !isTower && typeRoll < 0.72f;

        float scaleXZ = isTower
                ? lerp(0.66f, 0.88f, random3(gx, seq++, gz))
                : (isMedium ? lerp(0.76f, 1.02f, random3(gx, seq++, gz))
                            : lerp(0.46f, 0.70f, random3(gx, seq++, gz)));
        float scaleY = isTower
                ? lerp(1.65f, 2.20f, random3(gx, seq++, gz))
                : (isMedium ? lerp(0.72f, 1.05f, random3(gx, seq++, gz))
                            : lerp(0.42f, 0.68f, random3(gx, seq++, gz)));

        int baseCount = isTower ? (3 + (int) (random3(gx, seq++, gz) * 2f))
                : (isMedium ? (3 + (int) (random3(gx, seq++, gz) * 3f)) : (2 + (int) (random3(gx, seq++, gz) * 2f)));
        int midCount = isTower ? (5 + (int) (random3(gx, seq++, gz) * 3f))
                : (isMedium ? (4 + (int) (random3(gx, seq++, gz) * 3f)) : (2 + (int) (random3(gx, seq++, gz) * 2f)));
        int topCount = isTower ? (8 + (int) (random3(gx, seq++, gz) * 4f))
                : (isMedium ? (3 + (int) (random3(gx, seq++, gz) * 3f)) : (1 + (int) (random3(gx, seq++, gz) * 2f)));

        // Keep identical ellipsoid detail across LOD 1 and LOD 2 so ring transitions never pop.
        boolean emitSubLumps = step <= 2;
        boolean emitLightSubLumps = step == 4;

        // 1. Base lobes with underside sub-lumps so overhead clouds look bumpy, never flat slabs.
        for (int i = 0; i < baseCount; i++) {
            float angle = (i / (float) baseCount) * (float) (Math.PI * 2.0)
                    + (random3(gx, seq++, gz) - 0.5f) * 0.85f;
            float dist = (i == 0
                    ? random3(gx, seq++, gz) * 10f
                    : lerp(15f, 34f, random3(gx, seq++, gz))) * scaleXZ;
            float rx = lerp(24f, 34f, random3(gx, seq++, gz)) * scaleXZ;
            float rz = lerp(24f, 34f, random3(gx, seq++, gz)) * scaleXZ;
            float ry = lerp(15f, 24f, random3(gx, seq++, gz)) * (isTower ? 1.15f : scaleY);
            float ex = cx + (float) Math.cos(angle) * dist;
            float ey = baseY + lerp(8f, 20f, random3(gx, seq++, gz));
            float ez = cz + (float) Math.sin(angle) * dist;
            addEllipsoid(ex, ey, ez, rx, ry, rz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            if (emitSubLumps) {
                seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 4, true, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            } else if (emitLightSubLumps) {
                seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 1, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            }
        }

        // 2. Mid billowing shoulders.
        for (int i = 0; i < midCount; i++) {
            float angle = (i / (float) midCount) * (float) (Math.PI * 2.0)
                    + (random3(gx, seq++, gz) - 0.5f) * 0.95f;
            float dist = lerp(8f, isTower ? 28f : 36f, random3(gx, seq++, gz)) * scaleXZ;
            float rx = lerp(17f, 27f, random3(gx, seq++, gz)) * scaleXZ;
            float rz = lerp(17f, 27f, random3(gx, seq++, gz)) * scaleXZ;
            float ry = lerp(16f, 25f, random3(gx, seq++, gz)) * (isTower ? 1.35f : scaleY);
            float ex = cx + (float) Math.cos(angle) * dist;
            float ey = baseY + lerp(24f, 54f, random3(gx, seq++, gz)) * Math.min(1.55f, scaleY);
            float ez = cz + (float) Math.sin(angle) * dist;
            addEllipsoid(ex, ey, ez, rx, ry, rz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            if (emitSubLumps) {
                seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 3, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            } else if (emitLightSubLumps) {
                seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 1, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            }
        }

        // 3. Tall narrow vertical column spires with several continuous tapering bumpy peaks, or rounded crowns.
        if (isTower) {
            int turretCount = 2 + (int) (random3(gx, seq++, gz) * 2f);
            float heightScale = clamp01((scaleY - 1.50f) / 0.80f) * 0.28f + 0.86f;
            for (int t = 0; t < turretCount; t++) {
                float a = (t / (float) turretCount) * (float) (Math.PI * 2.0)
                        + random3(gx, seq++, gz) * 1.1f;
                float d = (t == 0 ? random3(gx, seq++, gz) * 9f : lerp(14f, 25f, random3(gx, seq++, gz))) * scaleXZ;
                float tx = cx + (float) Math.cos(a) * d;
                float tz = cz + (float) Math.sin(a) * d;
                float peakH = (t == 0 ? lerp(175f, 236f, random3(gx, seq++, gz))
                        : (t == 1 ? lerp(124f, 178f, random3(gx, seq++, gz))
                                  : lerp(88f, 134f, random3(gx, seq++, gz)))) * heightScale;
                float startH = 42f;
                int segments = Math.max(4, Math.min(8, (int) Math.ceil((peakH - startH) / 22f)));
                for (int seg = 0; seg < segments; seg++) {
                    float frac = segments <= 1 ? 1f : seg / (float) (segments - 1);
                    float jitA = random3(gx, seq++, gz) * (float) (Math.PI * 2.0);
                    float jitD = lerp(0f, 5.5f * (1f - 0.65f * frac), random3(gx, seq++, gz)) * scaleXZ;
                    float taper = 1f - 0.58f * frac;
                    float rx = lerp(16f, 22f, random3(gx, seq++, gz)) * scaleXZ * taper;
                    float rz = lerp(16f, 22f, random3(gx, seq++, gz)) * scaleXZ * taper;
                    float ry = lerp(21f, 28f, random3(gx, seq++, gz)) * (1f - 0.22f * frac);
                    float ey = baseY + lerp(startH, peakH, frac);
                    float ex = tx + (float) Math.cos(jitA) * jitD;
                    float ez = tz + (float) Math.sin(jitA) * jitD;
                    addEllipsoid(ex, ey, ez, rx, ry, rz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
                    if (emitSubLumps) {
                        seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 2, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
                    }
                }
            }
        } else {
            int turretCount = isMedium ? (1 + (int) (random3(gx, seq++, gz) * 2f)) : 1;
            float[] turretX = new float[turretCount];
            float[] turretZ = new float[turretCount];
            float[] turretBias = new float[turretCount];
            for (int t = 0; t < turretCount; t++) {
                float a = (t / (float) turretCount) * (float) (Math.PI * 2.0)
                        + random3(gx, seq++, gz) * 1.2f;
                float d = (t == 0 ? random3(gx, seq++, gz) * 10f : lerp(16f, 30f, random3(gx, seq++, gz))) * scaleXZ;
                turretX[t] = cx + (float) Math.cos(a) * d;
                turretZ[t] = cz + (float) Math.sin(a) * d;
                turretBias[t] = t == 0 ? 1.0f : lerp(0.72f, 0.94f, random3(gx, seq++, gz));
            }
            int tiersPerTurret = Math.max(1, (topCount + turretCount - 1) / turretCount);
            for (int i = 0; i < topCount; i++) {
                int t = i % turretCount;
                float tier = (i / turretCount) / (float) Math.max(1, tiersPerTurret - 1);
                float a = random3(gx, seq++, gz) * (float) (Math.PI * 2.0);
                float d = lerp(0f, 12f * (1f - 0.45f * tier), random3(gx, seq++, gz)) * scaleXZ;
                float taper = 1f - 0.28f * tier;
                float rx = lerp(12f, 20f, random3(gx, seq++, gz)) * scaleXZ * taper;
                float rz = lerp(12f, 20f, random3(gx, seq++, gz)) * scaleXZ * taper;
                float ry = lerp(12f, 20f, random3(gx, seq++, gz)) * scaleY * (1f - 0.18f * tier);
                float ey = baseY + lerp(36f, 92f, clamp01(tier * 0.65f + random3(gx, seq++, gz) * 0.35f)) * scaleY * turretBias[t];
                float ex = turretX[t] + (float) Math.cos(a) * d;
                float ez = turretZ[t] + (float) Math.sin(a) * d;
                addEllipsoid(ex, ey, ez, rx, ry, rz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
                if (emitSubLumps) {
                    seq = emitSubLumps(gx, gz, seq, ex, ey, ez, rx, ry, rz, 2, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
                }
            }
        }

        // 4. Irregular detached puff clumps (5-20 cubes each via 2-3 overlapping mini-ellipsoids).
        int clumpCount = step <= 2 ? (4 + (int) (random3(gx, seq++, gz) * 3f)) : 2;
        for (int i = 0; i < clumpCount; i++) {
            float a = (i / (float) clumpCount) * (float) (Math.PI * 2.0) + (random3(gx, seq++, gz) - 0.5f) * 0.65f;
            boolean highClump = (i % 2 == 0);
            float dist = (highClump
                    ? lerp(22f, 50f, random3(gx, seq++, gz))
                    : lerp(42f, 70f, random3(gx, seq++, gz))) * scaleXZ;
            float px = cx + (float) Math.cos(a) * dist;
            float pz = cz + (float) Math.sin(a) * dist;
            float py = highClump
                    ? baseY + lerp(58f, isTower ? 185f : 98f, random3(gx, seq++, gz)) * Math.min(1.4f, scaleY)
                    : baseY + lerp(14f, 44f, random3(gx, seq++, gz));
            int lobes = 2 + (int) (random3(gx, seq++, gz) * 2f);
            for (int l = 0; l < lobes; l++) {
                float ox = (l == 0 ? 0f : lerp(-3.6f, 3.6f, random3(gx, seq++, gz)));
                float oy = (l == 0 ? 0f : lerp(-2.6f, 2.8f, random3(gx, seq++, gz)));
                float oz = (l == 0 ? 0f : lerp(-3.6f, 3.6f, random3(gx, seq++, gz)));
                float rx = lerp(3.2f, 5.2f, random3(gx, seq++, gz));
                float ry = lerp(2.8f, 4.6f, random3(gx, seq++, gz));
                float rz = lerp(3.2f, 5.2f, random3(gx, seq++, gz));
                addEllipsoid(px + ox, py + oy, pz + oz, rx, ry, rz, true,
                        baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            }
        }
    }

    /** Scatters smaller overlapping cauliflower sub-lumps (~30% parent size) on top, flanks, and undersides. */
    private int emitSubLumps(int gx, int gz, int seq,
                             float px, float py, float pz,
                             float rx, float ry, float rz,
                             int count, boolean includeUnderside, float baseY,
                             float boxMinX, float boxMaxX,
                             float boxMinZ, float boxMaxZ) {
        for (int k = 0; k < count; k++) {
            float a = random3(gx, seq++, gz) * (float) (Math.PI * 2.0);
            boolean under = includeUnderside && k >= count - 2;
            float radFrac = under ? lerp(0.20f, 0.72f, random3(gx, seq++, gz))
                    : lerp(0.45f, 0.85f, random3(gx, seq++, gz));
            float yFrac = under ? lerp(-0.82f, -0.35f, random3(gx, seq++, gz))
                    : lerp(0.30f, 0.88f, random3(gx, seq++, gz));
            float sFrac = lerp(0.28f, 0.37f, random3(gx, seq++, gz));
            float sx = rx * sFrac;
            float sy = ry * sFrac;
            float sz = rz * sFrac;
            float lx = px + (float) Math.cos(a) * rx * radFrac;
            float ly = under ? Math.max(baseY - 6f, py + ry * yFrac) : Math.max(baseY + 4f, py + ry * yFrac);
            float lz = pz + (float) Math.sin(a) * rz * radFrac;
            addEllipsoid(lx, ly, lz, sx, sy, sz, false, baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }
        return seq;
    }

    private void addEllipsoid(float ex, float ey, float ez,
                              float rx, float ry, float rz, boolean isPuff,
                              float baseY, float boxMinX, float boxMaxX,
                              float boxMinZ, float boxMaxZ) {
        float maxTop = baseY - 12f + MAX_CLOUD_HEIGHT - 4f;
        if (ey + ry * MAX_NOISE_SCALE > maxTop) {
            ey = Math.max(baseY + 8f, maxTop - ry * MAX_NOISE_SCALE);
        }
        if (ex + rx * MAX_NOISE_SCALE < boxMinX || ex - rx * MAX_NOISE_SCALE > boxMaxX
                || ez + rz * MAX_NOISE_SCALE < boxMinZ || ez - rz * MAX_NOISE_SCALE > boxMaxZ) {
            return;
        }
        if (ellCount >= ellEx.length) {
            int next = ellEx.length * 2;
            ellEx = Arrays.copyOf(ellEx, next);
            ellEy = Arrays.copyOf(ellEy, next);
            ellEz = Arrays.copyOf(ellEz, next);
            ellRx = Arrays.copyOf(ellRx, next);
            ellRy = Arrays.copyOf(ellRy, next);
            ellRz = Arrays.copyOf(ellRz, next);
            ellInvRx = Arrays.copyOf(ellInvRx, next);
            ellInvRy = Arrays.copyOf(ellInvRy, next);
            ellInvRz = Arrays.copyOf(ellInvRz, next);
            ellIsPuff = Arrays.copyOf(ellIsPuff, next);
        }
        int i = ellCount++;
        ellEx[i] = ex;
        ellEy[i] = ey;
        ellEz[i] = ez;
        ellRx[i] = rx;
        ellRy[i] = ry;
        ellRz[i] = rz;
        ellInvRx[i] = 1f / rx;
        ellInvRy[i] = 1f / ry;
        ellInvRz[i] = 1f / rz;
        ellIsPuff[i] = isPuff;
    }

    /** Modulated lumpy floor height so overhead cloud bases curve naturally instead of flat slabs. */
    private float undersideFloor(float wx, float wz, float baseY) {
        float n1 = valueNoise2D(wx / 22f + 7.1f, wz / 22f - 3.4f);
        float n2 = valueNoise2D(wx / 9.5f - 15.2f, wz / 9.5f + 19.8f);
        return baseY - 10f + (n1 * 0.60f + n2 * 0.40f) * 24f;
    }

    /**
     * Tests occupancy over the pre-filtered column ellipsoid list and computes
     * per-lump sunlit-rim + crease-hollow depth so internal lobes remain clearly visible.
     */
    private byte evaluateColumnPoint(float wx, float wy, float wz, float localFloor,
                                     float sx, float sy, float sz) {
        if (wy < localFloor) {
            return 0;
        }
        boolean noiseEvaluated = false;
        float rScaleSq = 1f;
        byte result = 0;
        int bestCoreIdx = -1;
        float bestCoreD2 = 1e9f;
        float nearCore1D2 = 1e9f;
        float nearCore2D2 = 1e9f;
        int bestPuffIdx = -1;
        float bestPuffD2 = 1e9f;

        for (int c = 0; c < colEllCount; c++) {
            int i = colElls[c];
            float dx = (wx - ellEx[i]) * ellInvRx[i];
            float dy = (wy - ellEy[i]) * ellInvRy[i];
            float dz = (wz - ellEz[i]) * ellInvRz[i];
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > MAX_NOISE_SCALE_SQ) {
                continue;
            }
            if (!ellIsPuff[i]) {
                if (d2 < nearCore1D2) {
                    nearCore2D2 = nearCore1D2;
                    nearCore1D2 = d2;
                } else if (d2 < nearCore2D2) {
                    nearCore2D2 = d2;
                }
            }
            boolean inside;
            if (d2 < MIN_NOISE_SCALE_SQ) {
                inside = true;
            } else {
                if (!noiseEvaluated) {
                    float rs = radiusScale3D(wx, wy, wz);
                    rScaleSq = rs * rs;
                    noiseEvaluated = true;
                }
                inside = d2 <= rScaleSq;
            }
            if (!inside) {
                continue;
            }
            if (!ellIsPuff[i]) {
                result = 2;
                if (d2 < bestCoreD2) {
                    bestCoreD2 = d2;
                    bestCoreIdx = i;
                }
            } else {
                if (result == 0) {
                    result = 1;
                }
                if (d2 < bestPuffD2) {
                    bestPuffD2 = d2;
                    bestPuffIdx = i;
                }
            }
        }

        if (result == 0) {
            return 0;
        }
        int best = result == 2 ? bestCoreIdx : bestPuffIdx;
        float dx = (wx - ellEx[best]) * ellInvRx[best];
        float dy = (wy - ellEy[best]) * ellInvRy[best];
        float dz = (wz - ellEz[best]) * ellInvRz[best];
        float invLen = 1f / (float) Math.max(0.15, Math.sqrt(dx * dx + dy * dy + dz * dz));
        float lumpTop = clamp01((dy + 0.35f) / 1.00f);
        float lumpSun = clamp01(((dx * sx + dy * sy + dz * sz) * invLen) * 0.62f + 0.48f);
        float d2Ref = result == 2 ? bestCoreD2 : bestPuffD2;
        float rimRadial = clamp01((d2Ref - 0.50f) / 0.48f);
        float creaseDepth = result == 2 ? clamp01((1.28f - nearCore2D2) / 0.52f) : 0f;
        float underBelly = dy < -0.15f ? 0.10f * (1f - creaseDepth) * rimRadial : 0f;
        lastLumpShade = clamp01(0.50f * lumpTop + 0.32f * lumpSun + 0.18f * rimRadial + underBelly - 0.34f * creaseDepth);
        return result;
    }

    /** Tests whether world coordinate (wx, wy, wz) lies inside any gathered ellipsoid. */
    private boolean isPointInsideEllipsoids(float wx, float wy, float wz, float baseY) {
        float localFloor = undersideFloor(wx, wz, baseY);
        if (wy < localFloor) {
            return false;
        }
        boolean noiseEvaluated = false;
        float rScaleSq = 1f;
        for (int i = 0; i < ellCount; i++) {
            float dx = (wx - ellEx[i]) * ellInvRx[i];
            float dy = (wy - ellEy[i]) * ellInvRy[i];
            float dz = (wz - ellEz[i]) * ellInvRz[i];
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > MAX_NOISE_SCALE_SQ) continue;
            if (d2 < MIN_NOISE_SCALE_SQ) return true;
            if (!noiseEvaluated) {
                float rs = radiusScale3D(wx, wy, wz);
                rScaleSq = rs * rs;
                noiseEvaluated = true;
            }
            if (d2 <= rScaleSq) return true;
        }
        return false;
    }

    /**
     * Multi-octave 3D bump field: macro wave + medium lobe + crisp 1-2 cube
     * cauliflower surface bumps so surfaces never look smooth.
     */
    private float radiusScale3D(float wx, float wy, float wz) {
        float n1 = valueNoise3(wx / 20f, wy / 16f, wz / 20f);
        float n2 = valueNoise3(wx / 9.5f + 17.3f, wy / 8.5f - 9.1f, wz / 9.5f + 23.7f);
        float n3 = valueNoise3(wx / 4.4f + 41.7f, wy / 4.2f - 13.4f, wz / 4.4f + 29.1f);
        float combined = (n1 * 0.32f + n2 * 0.34f + n3 * 0.34f - 0.5f) * 2.0f;
        return 1.0f + 0.36f * combined;
    }

    private float valueNoise2D(float x, float z) {
        int x0 = floor(x), z0 = floor(z);
        float fx = fade(x - x0), fz = fade(z - z0);
        float a = lerp(random3(x0, 0, z0), random3(x0 + 1, 0, z0), fx);
        float b = lerp(random3(x0, 0, z0 + 1), random3(x0 + 1, 0, z0 + 1), fx);
        return lerp(a, b, fz);
    }

    private int volumeLayerCount(CloudSettings s) {
        return (int) Math.ceil(MAX_CLOUD_HEIGHT / (float) Math.max(1, s.cellSizeY));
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
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float smoothstep(float edge0, float edge1, float value) {
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    private static boolean hasAnyNeighbor6(byte[] occupied, int x, int y, int z, int w, int layers) {
        return isOccupied(occupied, x, y + 1, z, w, layers)
                || isOccupied(occupied, x, y - 1, z, w, layers)
                || isOccupied(occupied, x + 1, y, z, w, layers)
                || isOccupied(occupied, x - 1, y, z, w, layers)
                || isOccupied(occupied, x, y, z + 1, w, layers)
                || isOccupied(occupied, x, y, z - 1, w, layers);
    }

    private static int exposedFaces(byte[] occupied, int x, int y, int z, int w, int layers) {
        int count = 0;
        if (!isOccupied(occupied, x, y + 1, z, w, layers)) count++;
        if (!isOccupied(occupied, x, y - 1, z, w, layers)) count++;
        if (!isOccupied(occupied, x + 1, y, z, w, layers)) count++;
        if (!isOccupied(occupied, x - 1, y, z, w, layers)) count++;
        if (!isOccupied(occupied, x, y, z + 1, w, layers)) count++;
        if (!isOccupied(occupied, x, y, z - 1, w, layers)) count++;
        return count;
    }

    private static boolean isOccupied(byte[] occupied, int x, int y, int z, int w, int layers) {
        return x >= 0 && x < w && z >= 0 && z < w && y >= 0 && y < layers
                && occupied[index(x, y, z, w)] != 0;
    }

    private static int index(int x, int y, int z, int w) {
        return (y * w + z) * w + x;
    }

    private static final float[] EMPTY = new float[0];

    private static int pushLegacy(float[] out, int quads,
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

    private static int pushVolume(float[] out, int quads,
                                  float ax, float ay, float az,
                                  float bx, float by, float bz,
                                  float cx, float cy, float cz,
                                  float dx, float dy, float dz,
                                  int faceDir, float opacity,
                                  float la, float lb, float lc, float ld) {
        int o = quads * CloudEngine.VOLUME_FLOATS_PER_QUAD;
        out[o] = ax; out[o + 1] = ay; out[o + 2] = az;
        out[o + 3] = bx; out[o + 4] = by; out[o + 5] = bz;
        out[o + 6] = cx; out[o + 7] = cy; out[o + 8] = cz;
        out[o + 9] = dx; out[o + 10] = dy; out[o + 11] = dz;
        out[o + 12] = (float) faceDir;
        out[o + 13] = opacity;
        out[o + 14] = la;
        out[o + 15] = lb;
        out[o + 16] = lc;
        out[o + 17] = ld;
        return quads + 1;
    }
}
