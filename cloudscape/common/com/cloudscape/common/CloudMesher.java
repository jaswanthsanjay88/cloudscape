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
    public static final int VOLUME_REGION_CELLS = 32;
    public static final float MAX_CLOUD_HEIGHT = 150f;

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
    /** Maximum radius multiplier from 3D noise (~25% distortion -> max ~1.27, padded to 1.32). */
    private static final float MAX_NOISE_SCALE = 1.32f;
    private static final float MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
    /** Squared normalized radius guaranteed inside any ellipsoid even at minimum noise shrink. */
    private static final float MIN_NOISE_SCALE_SQ = 0.50f;
    /** Tiny tangent overlap on merged quads to prevent sub-pixel T-junction cracks. */
    private static final float EDGE_EPS = 0.002f;

    /** 7-step sun raymarch distances (in blocks) and step integration weights. */
    private static final float[] RAY_DIST = {5f, 11f, 19f, 29f, 42f, 58f, 78f};
    private static final float[] RAY_WEIGHT = {0.26f, 0.32f, 0.40f, 0.48f, 0.56f, 0.64f, 0.72f};
    private static final float SUN_MARCH_REACH = 80f;
    private static final float SUN_EXTINCTION_K = 1.05f;
    /** Max bilinear deviation allowed when merging adjacent coplanar quads. */
    private static final float MERGE_LIGHT_TOL = 0.018f;

    private final Noise2D noise = new Noise2D(0x5CA1E5L);
    private long volumeSeed = 0x5CA1E5L;

    /** Reusable per-mesher primitive buffers for ellipsoids overlapping the current tile. */
    private float[] ellEx = new float[128];
    private float[] ellEy = new float[128];
    private float[] ellEz = new float[128];
    private float[] ellRx = new float[128];
    private float[] ellRy = new float[128];
    private float[] ellRz = new float[128];
    private float[] ellInvRx = new float[128];
    private float[] ellInvRy = new float[128];
    private float[] ellInvRz = new float[128];
    private boolean[] ellIsPuff = new boolean[128];
    private int ellCount;

    /** Reusable thread-local buffers for volumetric occupancy and corner light smoothing. */
    private byte[] occBuf = new byte[0];
    private int[] colMinYBuf = new int[0];
    private int[] colMaxYBuf = new int[0];
    private float[] rawLightBuf = new float[0];
    private float[] smoothLightBuf = new float[0];
    private float[] cornerLightBuf = new float[0];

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
     * smooth per-vertex sun-raymarched lighting (6-8 steps), height-increasing
     * ambient light, 3D neighbour-averaged corner lights (no steps/checkerboards),
     * and outer edge puff classification (~70% opacity).
     */
    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s,
                                     int lodStep, float sunX, float sunY, float sunZ) {
        int step = lodStep <= 1 ? 1 : (lodStep == 2 ? 2 : (lodStep <= 4 ? 4 : 8));
        int baseXZ = Math.max(1, s.cellSizeXZ);
        int baseYStep = Math.max(1, s.cellSizeY);
        int n = Math.max(1, VOLUME_REGION_CELLS / step);
        // 2-voxel halo around tile so corner smoothing at tile borders uses identical world neighbors.
        int pad = 2;
        int w = n + pad * 2;
        float cs = baseXZ * (float) step;
        float cy = baseYStep * (float) step;
        int layers = (int) Math.ceil(MAX_CLOUD_HEIGHT / cy);

        float originX = (rx * (long) VOLUME_REGION_CELLS + offX) * (float) baseXZ;
        float originZ = (rz * (long) VOLUME_REGION_CELLS + offZ) * (float) baseXZ;
        float baseY = s.baseY;

        // Normalize lighting direction vector.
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

        // Gather ellipsoids touching the tile + 2-voxel halo.
        gatherEllipsoids(originX - pad * cs, originX + (n + pad) * cs,
                originZ - pad * cs, originZ + (n + pad) * cs, baseY);
        if (ellCount == 0) {
            return EMPTY;
        }

        int occSize = w * w * layers;
        int colSize = w * w;
        if (occBuf.length < occSize) {
            occBuf = new byte[occSize];
            rawLightBuf = new float[occSize];
            smoothLightBuf = new float[occSize];
        } else {
            Arrays.fill(occBuf, 0, occSize, (byte) 0);
        }
        if (colMinYBuf.length < colSize) {
            colMinYBuf = new int[colSize];
            colMaxYBuf = new int[colSize];
        }

        boolean anyOccupied = false;
        for (int z = -pad; z < n + pad; z++) {
            float worldZ = originZ + (z + 0.5f) * cs;
            int gz = z + pad;
            for (int x = -pad; x < n + pad; x++) {
                float worldX = originX + (x + 0.5f) * cs;
                int gx = x + pad;
                int cIdx = gz * w + gx;
                colMinYBuf[cIdx] = layers;
                colMaxYBuf[cIdx] = -1;

                float maxY = -1f;
                for (int i = 0; i < ellCount; i++) {
                    float dx = (worldX - ellEx[i]) * ellInvRx[i];
                    float dz = (worldZ - ellEz[i]) * ellInvRz[i];
                    if (dx * dx + dz * dz <= MAX_NOISE_SCALE_SQ) {
                        float top = ellEy[i] + ellRy[i] * MAX_NOISE_SCALE;
                        if (top > maxY) {
                            maxY = top;
                        }
                    }
                }
                if (maxY < baseY) {
                    continue;
                }

                int topLayer = Math.min(layers, (int) Math.ceil((maxY - baseY) / cy));
                for (int y = 0; y < topLayer; y++) {
                    float worldY = baseY + (y + 0.5f) * cy;
                    byte kind = evaluatePoint(worldX, worldY, worldZ, baseY);
                    if (kind != 0) {
                        occBuf[index(gx, y, gz, w)] = kind;
                        if (y < colMinYBuf[cIdx]) colMinYBuf[cIdx] = y;
                        if (y > colMaxYBuf[cIdx]) colMaxYBuf[cIdx] = y;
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
                int gz = z + pad;
                for (int x = 0; x < n; x++) {
                    int gx = x + pad;
                    if (occBuf[index(gx, y, gz, w)] == 0) {
                        continue;
                    }
                    faceCount += exposedFaces(occBuf, gx, y, gz, w, layers);
                }
            }
        }

        if (faceCount == 0) {
            return EMPTY;
        }

        // Expand ellipsoid search toward the sun so shadows cast across tile borders seamlessly.
        float rayMinX = originX - pad * cs + Math.min(0f, sx * SUN_MARCH_REACH);
        float rayMaxX = originX + (n + pad) * cs + Math.max(0f, sx * SUN_MARCH_REACH);
        float rayMinZ = originZ - pad * cs + Math.min(0f, sz * SUN_MARCH_REACH);
        float rayMaxZ = originZ + (n + pad) * cs + Math.max(0f, sz * SUN_MARCH_REACH);
        gatherEllipsoids(rayMinX, rayMaxX, rayMinZ, rayMaxZ, baseY);

        // Compute per-voxel volumetric light (7-step sun march + height ambient) for occupied voxels.
        for (int y = 0; y < layers; y++) {
            float worldY = baseY + (y + 0.5f) * cy;
            for (int gz = 0; gz < w; gz++) {
                float worldZ = originZ + (gz - pad + 0.5f) * cs;
                int rowCol = gz * w;
                for (int gx = 0; gx < w; gx++) {
                    int idx = index(gx, y, gz, w);
                    if (occBuf[idx] == 0) {
                        continue;
                    }
                    float worldX = originX + (gx - pad + 0.5f) * cs;
                    float sunLight = marchSunTransmittance(worldX, worldY, worldZ, sx, sy, sz, baseY);

                    int cIdx = rowCol + gx;
                    int minY = colMinYBuf[cIdx];
                    int maxY = colMaxYBuf[cIdx];
                    float hCloud = clamp01((worldY - baseY) / 115f);
                    float colSpan = Math.max(cy, (maxY - minY + 1) * cy);
                    float hLocal = clamp01((worldY - (baseY + minY * cy)) / colSpan);
                    float ambient = 0.05f + 0.19f * hCloud + 0.13f * hLocal;

                    rawLightBuf[idx] = clamp01(ambient + sunLight * (1.0f - ambient) * 0.98f);
                }
            }
        }

        // Pass 1 smoothing: 3D weighted average over occupied neighbors ([-1..n] halo).
        for (int y = 0; y < layers; y++) {
            for (int gz = 1; gz < w - 1; gz++) {
                for (int gx = 1; gx < w - 1; gx++) {
                    int idx = index(gx, y, gz, w);
                    if (occBuf[idx] == 0) {
                        continue;
                    }
                    float sum = rawLightBuf[idx] * 4.0f;
                    float weightSum = 4.0f;
                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = y + dy;
                        if (ny < 0 || ny >= layers) {
                            continue;
                        }
                        for (int dz = -1; dz <= 1; dz++) {
                            int nz = gz + dz;
                            for (int dx = -1; dx <= 1; dx++) {
                                if (dx == 0 && dy == 0 && dz == 0) {
                                    continue;
                                }
                                int nx = gx + dx;
                                int nIdx = index(nx, ny, nz, w);
                                if (occBuf[nIdx] != 0) {
                                    int d2 = dx * dx + dy * dy + dz * dz;
                                    float wt = d2 == 1 ? 2.0f : (d2 == 2 ? 1.2f : 0.7f);
                                    sum += rawLightBuf[nIdx] * wt;
                                    weightSum += wt;
                                }
                            }
                        }
                    }
                    smoothLightBuf[idx] = sum / weightSum;
                }
            }
        }

        // Pass 2 smoothing: average smoothed voxel lights at every shared grid corner (0..n).
        int cw = n + 1;
        int cornerSize = cw * cw * (layers + 1);
        if (cornerLightBuf.length < cornerSize) {
            cornerLightBuf = new float[cornerSize];
        }
        for (int cyIdx = 0; cyIdx <= layers; cyIdx++) {
            for (int cz = 0; cz <= n; cz++) {
                for (int cx = 0; cx <= n; cx++) {
                    float sum = 0f;
                    int count = 0;
                    for (int oy = 0; oy < 2; oy++) {
                        int vy = cyIdx - 1 + oy;
                        if (vy < 0 || vy >= layers) {
                            continue;
                        }
                        for (int oz = 0; oz < 2; oz++) {
                            int vz = cz + pad - 1 + oz;
                            for (int ox = 0; ox < 2; ox++) {
                                int vx = cx + pad - 1 + ox;
                                int vIdx = index(vx, vy, vz, w);
                                if (occBuf[vIdx] != 0) {
                                    sum += smoothLightBuf[vIdx];
                                    count++;
                                }
                            }
                        }
                    }
                    cornerLightBuf[cornerIndex(cx, cyIdx, cz, cw)] = count > 0 ? (sum / count) : 0.5f;
                }
            }
        }

        float[] out = new float[faceCount * CloudEngine.VOLUME_FLOATS_PER_QUAD];
        int quads = emitGreedyVolumeFaces(occBuf, cornerLightBuf, n, pad, w, cw, layers, step, cs, cy, baseY, out);
        return quads == 0 ? EMPTY
                : (quads == faceCount ? out : Arrays.copyOf(out, quads * CloudEngine.VOLUME_FLOATS_PER_QUAD));
    }

    /**
     * Marches 7 steps toward the sun through continuous ellipsoid density to yield
     * smooth self-shadowing: {@code exp(-k * filledAmount)}.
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
     * Emits exposed faces, tags core faces (100% opaque) vs small edge puffs
     * (~70% translucent), and greedily merges coplanar rectangles whose corner
     * light remains bilinear within {@link #MERGE_LIGHT_TOL} so shadows stay smooth
     * without T-junction seams or sharp cube steps.
     */
    private static int emitGreedyVolumeFaces(byte[] occupied, float[] cornerLight,
                                             int n, int pad, int w, int cw, int layers,
                                             int step, float cs, float cy, float baseY, float[] out) {
        int quads = 0;
        int maxSpanXZ = Math.max(4, Math.round(32f / cs));
        int maxSpanY = Math.max(4, Math.round(32f / cy));
        byte[] maskXZ = new byte[n * n];
        byte[] maskSide = new byte[n * layers];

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
                        byte kind = occupied[index(gx, y, gz, w)];
                        if (kind != 0 && !isOccupied(occupied, gx, ny, gz, w, layers)) {
                            boolean edge = kind == 1 || (step <= 2 && neighbourCount6(occupied, gx, y, gz, w, layers) <= 2);
                            maskXZ[row + x] = (byte) (edge ? 2 : 1);
                            any = true;
                        } else {
                            maskXZ[row + x] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeY = baseY + cyPlane * cy;
                for (int z = 0; z < n; z++) {
                    for (int x = 0; x < n; x++) {
                        byte val = maskXZ[z * n + x];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && maskXZ[z * n + x + rw] == val) {
                            int candW = rw + 1;
                            if (!canMergeSpanXZ(cornerLight, cw, x, z, cyPlane, candW, 1)) {
                                break;
                            }
                            rw = candW;
                        }
                        int rh = 1;
                        growZ:
                        while (z + rh < n && rh < maxSpanXZ) {
                            int rRow = (z + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (maskXZ[rRow + x + kx] != val) {
                                    break growZ;
                                }
                            }
                            int candH = rh + 1;
                            if (!canMergeSpanXZ(cornerLight, cw, x, z, cyPlane, rw, candH)) {
                                break growZ;
                            }
                            rh = candH;
                        }
                        for (int dz = 0; dz < rh; dz++) {
                            int rRow = (z + dz) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                maskXZ[rRow + x + dx] = 0;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rh) * cs + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = cornerLight[cornerIndex(x, cyPlane, z, cw)];
                        float l10 = cornerLight[cornerIndex(x + rw, cyPlane, z, cw)];
                        float l11 = cornerLight[cornerIndex(x + rw, cyPlane, z + rh, cw)];
                        float l01 = cornerLight[cornerIndex(x, cyPlane, z + rh, cw)];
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
                        byte kind = occupied[index(gx, y, gz, w)];
                        if (kind != 0 && !isOccupied(occupied, nx, y, gz, w, layers)) {
                            boolean edge = kind == 1 || (step <= 2 && neighbourCount6(occupied, gx, y, gz, w, layers) <= 2);
                            maskSide[row + z] = (byte) (edge ? 2 : 1);
                            any = true;
                        } else {
                            maskSide[row + z] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeX = cxPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int z = 0; z < n; z++) {
                        byte val = maskSide[y * n + z];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (z + rw < n && rw < maxSpanXZ && maskSide[y * n + z + rw] == val) {
                            int candW = rw + 1;
                            if (!canMergeSpanZY(cornerLight, cw, cxPlane, z, y, candW, 1)) {
                                break;
                            }
                            rw = candW;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kz = 0; kz < rw; kz++) {
                                if (maskSide[rRow + z + kz] != val) {
                                    break growY;
                                }
                            }
                            int candH = rh + 1;
                            if (!canMergeSpanZY(cornerLight, cw, cxPlane, z, y, rw, candH)) {
                                break growY;
                            }
                            rh = candH;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dz = 0; dz < rw; dz++) {
                                maskSide[rRow + z + dz] = 0;
                            }
                        }
                        float z0 = z * cs - EDGE_EPS;
                        float z1 = (z + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = cornerLight[cornerIndex(cxPlane, y, z, cw)];
                        float l10 = cornerLight[cornerIndex(cxPlane, y, z + rw, cw)];
                        float l11 = cornerLight[cornerIndex(cxPlane, y + rh, z + rw, cw)];
                        float l01 = cornerLight[cornerIndex(cxPlane, y + rh, z, cw)];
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
                        byte kind = occupied[index(gx, y, gz, w)];
                        if (kind != 0 && !isOccupied(occupied, gx, y, nz, w, layers)) {
                            boolean edge = kind == 1 || (step <= 2 && neighbourCount6(occupied, gx, y, gz, w, layers) <= 2);
                            maskSide[row + x] = (byte) (edge ? 2 : 1);
                            any = true;
                        } else {
                            maskSide[row + x] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                float planeZ = czPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int x = 0; x < n; x++) {
                        byte val = maskSide[y * n + x];
                        if (val == 0) {
                            continue;
                        }
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && maskSide[y * n + x + rw] == val) {
                            int candW = rw + 1;
                            if (!canMergeSpanXY(cornerLight, cw, x, y, czPlane, candW, 1)) {
                                break;
                            }
                            rw = candW;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (maskSide[rRow + x + kx] != val) {
                                    break growY;
                                }
                            }
                            int candH = rh + 1;
                            if (!canMergeSpanXY(cornerLight, cw, x, y, czPlane, rw, candH)) {
                                break growY;
                            }
                            rh = candH;
                        }
                        for (int dy = 0; dy < rh; dy++) {
                            int rRow = (y + dy) * n;
                            for (int dx = 0; dx < rw; dx++) {
                                maskSide[rRow + x + dx] = 0;
                            }
                        }
                        float x0 = x * cs - EDGE_EPS;
                        float x1 = (x + rw) * cs + EDGE_EPS;
                        float y0 = baseY + y * cy - EDGE_EPS;
                        float y1 = baseY + (y + rh) * cy + EDGE_EPS;
                        float opacity = val == 2 ? EDGE_OPACITY : CORE_OPACITY;
                        float l00 = cornerLight[cornerIndex(x, y, czPlane, cw)];
                        float l10 = cornerLight[cornerIndex(x + rw, y, czPlane, cw)];
                        float l11 = cornerLight[cornerIndex(x + rw, y + rh, czPlane, cw)];
                        float l01 = cornerLight[cornerIndex(x, y + rh, czPlane, cw)];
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

    private static boolean canMergeSpanXZ(float[] cl, int cw, int x, int z, int yPlane, int rw, int rh) {
        float c00 = cl[cornerIndex(x, yPlane, z, cw)];
        float c10 = cl[cornerIndex(x + rw, yPlane, z, cw)];
        float c11 = cl[cornerIndex(x + rw, yPlane, z + rh, cw)];
        float c01 = cl[cornerIndex(x, yPlane, z + rh, cw)];
        for (int dz = 0; dz <= rh; dz++) {
            float tz = dz / (float) rh;
            float left = lerp(c00, c01, tz);
            float right = lerp(c10, c11, tz);
            for (int dx = 0; dx <= rw; dx++) {
                float approx = lerp(left, right, dx / (float) rw);
                float exact = cl[cornerIndex(x + dx, yPlane, z + dz, cw)];
                if (Math.abs(exact - approx) > MERGE_LIGHT_TOL) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean canMergeSpanZY(float[] cl, int cw, int xPlane, int z, int y, int rw, int rh) {
        float c00 = cl[cornerIndex(xPlane, y, z, cw)];
        float c10 = cl[cornerIndex(xPlane, y, z + rw, cw)];
        float c11 = cl[cornerIndex(xPlane, y + rh, z + rw, cw)];
        float c01 = cl[cornerIndex(xPlane, y + rh, z, cw)];
        for (int dy = 0; dy <= rh; dy++) {
            float ty = dy / (float) rh;
            float left = lerp(c00, c01, ty);
            float right = lerp(c10, c11, ty);
            for (int dz = 0; dz <= rw; dz++) {
                float approx = lerp(left, right, dz / (float) rw);
                float exact = cl[cornerIndex(xPlane, y + dy, z + dz, cw)];
                if (Math.abs(exact - approx) > MERGE_LIGHT_TOL) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean canMergeSpanXY(float[] cl, int cw, int x, int y, int zPlane, int rw, int rh) {
        float c00 = cl[cornerIndex(x, y, zPlane, cw)];
        float c10 = cl[cornerIndex(x + rw, y, zPlane, cw)];
        float c11 = cl[cornerIndex(x + rw, y + rh, zPlane, cw)];
        float c01 = cl[cornerIndex(x, y + rh, zPlane, cw)];
        for (int dy = 0; dy <= rh; dy++) {
            float ty = dy / (float) rh;
            float left = lerp(c00, c01, ty);
            float right = lerp(c10, c11, ty);
            for (int dx = 0; dx <= rw; dx++) {
                float approx = lerp(left, right, dx / (float) rw);
                float exact = cl[cornerIndex(x + dx, y + dy, zPlane, cw)];
                if (Math.abs(exact - approx) > MERGE_LIGHT_TOL) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Estimates percentage of sky columns occupied by clouds over a 1536x1536 area. */
    public float measureSkyCoverPercent(CloudSettings s) {
        int layers = volumeLayerCount(s);
        float cy = Math.max(1, s.cellSizeY);
        float baseY = s.baseY;
        gatherEllipsoids(-768f, 768f, -768f, 768f, baseY);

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

        gatherEllipsoids(-320f, 320f, -320f, 320f, baseY);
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
     * Collects all ellipsoids (and nearby detached puffs) from every jittered-grid
     * cluster whose maximum reach can overlap the world-space XZ box.
     */
    private void gatherEllipsoids(float minX, float maxX, float minZ, float maxZ, float baseY) {
        ellCount = 0;
        int gx0 = floor((minX - MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gx1 = floor((maxX + MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gz0 = floor((minZ - MAX_CLUSTER_REACH) / CLUSTER_GRID);
        int gz1 = floor((maxZ + MAX_CLUSTER_REACH) / CLUSTER_GRID);

        for (int gz = gz0; gz <= gz1; gz++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                emitClusterEllipsoids(gx, gz, baseY, minX, maxX, minZ, maxZ);
            }
        }
    }

    /**
     * Deterministically generates one cloud cluster for jittered grid cell (gx, gz):
     * 8-20 overlapping ellipsoids (large base lobes sliced flat at baseY, medium
     * billowing side lobes, smaller rounded turret crowns) plus 2-4 tiny detached puffs.
     */
    private void emitClusterEllipsoids(int gx, int gz, float baseY,
                                       float boxMinX, float boxMaxX,
                                       float boxMinZ, float boxMaxZ) {
        int seq = 1;
        // Random skips for wide blue gaps (~28% of grid cells skipped).
        if (random3(gx, seq++, gz) < 0.28f) {
            return;
        }

        float cx = (gx + 0.15f + 0.70f * random3(gx, seq++, gz)) * CLUSTER_GRID;
        float cz = (gz + 0.15f + 0.70f * random3(gx, seq++, gz)) * CLUSTER_GRID;

        // Coarse cluster-level bounding check before emitting its individual ellipsoids.
        if (cx + MAX_CLUSTER_REACH < boxMinX || cx - MAX_CLUSTER_REACH > boxMaxX
                || cz + MAX_CLUSTER_REACH < boxMinZ || cz - MAX_CLUSTER_REACH > boxMaxZ) {
            return;
        }

        boolean isTower = random3(gx, seq++, gz) > 0.34f;
        float scaleXZ = isTower
                ? lerp(0.98f, 1.24f, random3(gx, seq++, gz))
                : lerp(0.68f, 0.94f, random3(gx, seq++, gz));
        float scaleY = isTower
                ? lerp(1.08f, 1.42f, random3(gx, seq++, gz))
                : lerp(0.56f, 0.86f, random3(gx, seq++, gz));

        // 8 to 20 overlapping ellipsoids per cluster.
        int baseCount = isTower
                ? (4 + (int) (random3(gx, seq++, gz) * 3f))
                : (3 + (int) (random3(gx, seq++, gz) * 3f));
        int midCount = isTower
                ? (5 + (int) (random3(gx, seq++, gz) * 4f))
                : (3 + (int) (random3(gx, seq++, gz) * 3f));
        int topCount = isTower
                ? (4 + (int) (random3(gx, seq++, gz) * 3f))
                : (2 + (int) (random3(gx, seq++, gz) * 3f));

        // 1. Large ellipsoids near the base (lower halves sit below baseY and get cut flat).
        for (int i = 0; i < baseCount; i++) {
            float angle = (i / (float) baseCount) * (float) (Math.PI * 2.0)
                    + (random3(gx, seq++, gz) - 0.5f) * 0.85f;
            float dist = (i == 0
                    ? random3(gx, seq++, gz) * 12f
                    : lerp(18f, 42f, random3(gx, seq++, gz))) * scaleXZ;
            float rx = lerp(26f, 38f, random3(gx, seq++, gz)) * scaleXZ;
            float rz = lerp(26f, 38f, random3(gx, seq++, gz)) * scaleXZ;
            float ry = lerp(18f, 28f, random3(gx, seq++, gz)) * scaleY;
            float ey = baseY + lerp(2f, 12f, random3(gx, seq++, gz));
            addEllipsoid(cx + (float) Math.cos(angle) * dist, ey,
                    cz + (float) Math.sin(angle) * dist, rx, ry, rz, false,
                    baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }

        // 2. Medium billowing ellipsoids stacked around the sides and middle.
        for (int i = 0; i < midCount; i++) {
            float angle = (i / (float) midCount) * (float) (Math.PI * 2.0)
                    + (random3(gx, seq++, gz) - 0.5f) * 1.0f;
            float dist = lerp(10f, 40f, random3(gx, seq++, gz)) * scaleXZ;
            float rx = lerp(18f, 30f, random3(gx, seq++, gz)) * scaleXZ;
            float rz = lerp(18f, 30f, random3(gx, seq++, gz)) * scaleXZ;
            float ry = lerp(18f, 28f, random3(gx, seq++, gz)) * scaleY;
            float ey = baseY + lerp(20f, 52f, random3(gx, seq++, gz)) * scaleY;
            addEllipsoid(cx + (float) Math.cos(angle) * dist, ey,
                    cz + (float) Math.sin(angle) * dist, rx, ry, rz, false,
                    baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }

        // 3. Smaller rounded turret ellipsoids stacked on top (1-3 distinct domes per cluster).
        int turretCount = isTower
                ? (2 + (int) (random3(gx, seq++, gz) * 2f))
                : (1 + (int) (random3(gx, seq++, gz) * 2f));
        float[] turretX = new float[turretCount];
        float[] turretZ = new float[turretCount];
        float[] turretBias = new float[turretCount];
        for (int t = 0; t < turretCount; t++) {
            float a = (t / (float) turretCount) * (float) (Math.PI * 2.0)
                    + random3(gx, seq++, gz) * 1.4f;
            float d = (t == 0
                    ? random3(gx, seq++, gz) * 14f
                    : lerp(18f, 34f, random3(gx, seq++, gz))) * scaleXZ;
            turretX[t] = cx + (float) Math.cos(a) * d;
            turretZ[t] = cz + (float) Math.sin(a) * d;
            turretBias[t] = t == 0 ? 1.0f : lerp(0.65f, 0.90f, random3(gx, seq++, gz));
        }
        int tiersPerTurret = Math.max(1, (topCount + turretCount - 1) / turretCount);
        for (int i = 0; i < topCount; i++) {
            int t = i % turretCount;
            float tier = (i / turretCount) / (float) tiersPerTurret;
            float a = random3(gx, seq++, gz) * (float) (Math.PI * 2.0);
            float d = lerp(0f, 14f * (1f - 0.35f * tier), random3(gx, seq++, gz)) * scaleXZ;
            float rx = lerp(13f, 23f, random3(gx, seq++, gz)) * scaleXZ * (1f - 0.20f * tier);
            float rz = lerp(13f, 23f, random3(gx, seq++, gz)) * scaleXZ * (1f - 0.20f * tier);
            float ry = lerp(13f, 23f, random3(gx, seq++, gz)) * scaleY * (1f - 0.14f * tier);
            float ey = baseY + lerp(44f, 94f, tier * 0.65f + random3(gx, seq++, gz) * 0.35f)
                    * scaleY * turretBias[t];
            addEllipsoid(turretX[t] + (float) Math.cos(a) * d, ey,
                    turretZ[t] + (float) Math.sin(a) * d, rx, ry, rz, false,
                    baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }

        // 4. Tiny detached puffs near each cluster (3-5 small floating puffs, including crown wisps).
        int puffCount = 3 + (int) (random3(gx, seq++, gz) * 3f);
        for (int i = 0; i < puffCount; i++) {
            float a = random3(gx, seq++, gz) * (float) (Math.PI * 2.0);
            boolean highPuff = (i <= 1) && random3(gx, seq++, gz) > 0.38f;
            float dist = (highPuff
                    ? lerp(18f, 48f, random3(gx, seq++, gz))
                    : lerp(52f, 82f, random3(gx, seq++, gz))) * scaleXZ;
            float rx = lerp(6f, 12f, random3(gx, seq++, gz));
            float rz = lerp(6f, 12f, random3(gx, seq++, gz));
            float ry = lerp(6f, 11f, random3(gx, seq++, gz));
            float ey = highPuff
                    ? baseY + lerp(64f, 102f, random3(gx, seq++, gz)) * scaleY
                    : baseY + lerp(6f, 36f, random3(gx, seq++, gz)) * scaleY;
            addEllipsoid(cx + (float) Math.cos(a) * dist, ey,
                    cz + (float) Math.sin(a) * dist, rx, ry, rz, true,
                    baseY, boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }
    }

    private void addEllipsoid(float ex, float ey, float ez,
                              float rx, float ry, float rz, boolean isPuff,
                              float baseY, float boxMinX, float boxMaxX,
                              float boxMinZ, float boxMaxZ) {
        // Clamp top strictly inside MAX_CLOUD_HEIGHT so no crown is ever sliced flat on top.
        float maxTop = baseY + MAX_CLOUD_HEIGHT - 4f;
        if (ey + ry * MAX_NOISE_SCALE > maxTop) {
            ey = Math.max(baseY + 8f, maxTop - ry * MAX_NOISE_SCALE);
        }
        // Cull ellipsoids whose noise-expanded footprint cannot touch the requested box.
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

    /** Returns 0 if outside, 1 if only in detached puffs, or 2 if inside main cloud body. */
    private byte evaluatePoint(float wx, float wy, float wz, float baseY) {
        if (wy < baseY) {
            return 0;
        }
        boolean noiseEvaluated = false;
        float rScaleSq = 1f;
        byte result = 0;
        for (int i = 0; i < ellCount; i++) {
            float dx = (wx - ellEx[i]) * ellInvRx[i];
            float dy = (wy - ellEy[i]) * ellInvRy[i];
            float dz = (wz - ellEz[i]) * ellInvRz[i];
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > MAX_NOISE_SCALE_SQ) {
                continue;
            }
            if (d2 < MIN_NOISE_SCALE_SQ) {
                if (!ellIsPuff[i]) {
                    return 2;
                }
                result = 1;
                continue;
            }
            if (!noiseEvaluated) {
                float rs = radiusScale3D(wx, wy, wz);
                rScaleSq = rs * rs;
                noiseEvaluated = true;
            }
            if (d2 <= rScaleSq) {
                if (!ellIsPuff[i]) {
                    return 2;
                }
                result = 1;
            }
        }
        return result;
    }

    /**
     * Tests whether world coordinate (wx, wy, wz) lies inside any gathered ellipsoid
     * with ~25% 3D noise radius distortion. Everything below baseY is cut flat.
     */
    private boolean isPointInsideEllipsoids(float wx, float wy, float wz, float baseY) {
        return evaluatePoint(wx, wy, wz, baseY) != 0;
    }

    /** Two-octave world-space 3D noise distorting ellipsoid radii by ~25%. */
    private float radiusScale3D(float wx, float wy, float wz) {
        float n1 = valueNoise3(wx / 26f, wy / 22f, wz / 26f);
        float n2 = valueNoise3(wx / 12f + 17.3f, wy / 11f - 9.1f, wz / 12f + 23.7f);
        float combined = (n1 * 0.65f + n2 * 0.35f - 0.5f) * 2.0f;
        return 1.0f + 0.27f * combined;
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

    private static int neighbourCount6(byte[] occupied, int x, int y, int z, int w, int layers) {
        int count = 0;
        if (isOccupied(occupied, x, y + 1, z, w, layers)) count++;
        if (isOccupied(occupied, x, y - 1, z, w, layers)) count++;
        if (isOccupied(occupied, x + 1, y, z, w, layers)) count++;
        if (isOccupied(occupied, x - 1, y, z, w, layers)) count++;
        if (isOccupied(occupied, x, y, z + 1, w, layers)) count++;
        if (isOccupied(occupied, x, y, z - 1, w, layers)) count++;
        return count;
    }

    private static boolean isOccupied(byte[] occupied, int x, int y, int z, int w, int layers) {
        return x >= 0 && x < w && z >= 0 && z < w && y >= 0 && y < layers
                && occupied[index(x, y, z, w)] != 0;
    }

    private static int index(int x, int y, int z, int w) {
        return (y * w + z) * w + x;
    }

    private static int cornerIndex(int cx, int cy, int cz, int cw) {
        return (cy * cw + cz) * cw + cx;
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
