package com.cloudscape.common;

import java.util.Arrays;

/**
 * Exact Java port of cloud_reference.py for volumetric cloud shape and lighting.
 * <p>
 * Constants: cell=4, grid=320, baseY=192, height=240 blocks (NY=60), SEED=1234.
 * Sampling runs in world coordinates with clusters gathered from neighbouring
 * grid squares so nothing is clipped at region borders. Only exposed faces are
 * emitted and meshed off-thread; beyond 600 blocks LOD switches to 8-block cells.
 */
public final class CloudMesher {
    public static final int REGION_CELLS = 8;
    public static final int VOLUME_REGION_CELLS = 32;
    public static final float MAX_CLOUD_HEIGHT = 240f;
    public static final int DEFAULT_SEED = 1234;

    /** Face direction indices: 0=+Y, 1=-Y, 2=+X, 3=-X, 4=+Z, 5=-Z. */
    public static final int FACE_TOP = 0;
    public static final int FACE_BOTTOM = 1;
    public static final int FACE_EAST = 2;
    public static final int FACE_WEST = 3;
    public static final int FACE_SOUTH = 4;
    public static final int FACE_NORTH = 5;
    public static final int FACE_COUNT = 6;

    /** Dense core is 100% opaque; soft feathered edge puffs blend around 38%-70% opacity. */
    public static final float CORE_OPACITY = 1.00f;
    public static final float EDGE_OPACITY = 0.68f;
    private static final float EDGE_MIN_OPACITY = 0.36f;

    /** Exact grid & sun constants from cloud_reference.py. */
    private static final float CELL_SIZE = 4f;
    private static final float CLUSTER_GRID = 320f;
    /** Worst-case reach from grid-cell min corner (0.8*320 + 270) so nothing clips at borders. */
    private static final float CLUSTER_GATHER_PAD = 530f;
    private static final float MAX_CLUSTER_REACH = 270f;
    /** Bounding envelope for fbm-perturbed ellipsoid d < 1 + 0.8*(w - 0.5) <= 1.4. */
    private static final float MAX_ENVELOPE = 1.4f;
    private static final float MAX_ENVELOPE_SQ = MAX_ENVELOPE * MAX_ENVELOPE;
    private static final float MIN_ENVELOPE_SQ = 0.3599f;
    /** 8 sun march steps of 2 cells (8 blocks) = 64 blocks reach. */
    private static final float SUN_STEP_BLOCKS = 8f;
    private static final int SUN_STEPS = 8;
    private static final float SUN_MARCH_REACH = SUN_STEP_BLOCKS * SUN_STEPS;
    private static final float AO_OFFSET_BLOCKS = 8f;
    /** Tiny tangent overlap on merged quads to prevent sub-pixel T-junction cracks. */
    private static final float EDGE_EPS = 0.002f;
    /** Tight light tolerance when greedily merging adjacent coplanar faces. */
    private static final float MERGE_LIGHT_TOL = 0.014f;

    private final Noise2D noise = new Noise2D(DEFAULT_SEED);
    private int volumeSeed = DEFAULT_SEED;

    /** Reusable per-mesher primitive buffers for ellipsoids overlapping the current tile. */
    private float[] ellEx = new float[512];
    private float[] ellEy = new float[512];
    private float[] ellEz = new float[512];
    private float[] ellA = new float[512];
    private float[] ellB = new float[512];
    private float[] ellInvA = new float[512];
    private float[] ellInvB = new float[512];
    private float[] ellClusterH = new float[512];
    private int ellCount;
    private int[] colElls = new int[128];
    private int colEllCount;

    /** Per-point owning cluster height & density margin produced by {@link #evaluateColumnPoint}. */
    private float lastClusterH = 140f;
    private float lastMargin = 0f;

    /** Reusable thread-local buffers for volumetric occupancy, edge opacity, cluster H, lighting, and slice AO. */
    private byte[] occBuf = new byte[0];
    private float[] opacityBuf = new float[0];
    private float[] clusterHBuf = new float[0];
    private float[] rawLightBuf = new float[0];
    private byte[] sliceMaskBuf = new byte[0];
    private float[] sliceLightBuf = new float[0];
    private float[] sliceOpacityBuf = new float[0];
    private float[] sliceCornerLightBuf = new float[0];

    public void setSeed(long seed) {
        noise.setSeed(seed);
        if (seed == DEFAULT_SEED) {
            volumeSeed = DEFAULT_SEED;
        } else {
            volumeSeed = (int) (seed ^ (seed >>> 32));
        }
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

    public float[] buildRegion(int rx, int rz, int offX, int offZ, CloudSettings s) {
        int n = REGION_CELLS;
        int w = n + 2;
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
                    if (ly + 1 >= h) {
                        quads = pushLegacy(out, quads,
                                x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1, 1.00f);
                    }
                    if (ly == 0) {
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
        return buildVolumeRegion(rx, rz, offX, offZ, s, 1, 0.35f, 0.85f, 0.40f);
    }

    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s, int lodStep) {
        return buildVolumeRegion(rx, rz, offX, offZ, s, lodStep, 0.35f, 0.85f, 0.40f);
    }

    /**
     * Builds one 3D volumetric cloud tile at the given LOD step (0 = 2-block high detail,
     * 1 = 4-block standard, 2 = 8-block far LOD) matching cloud_reference.py shape and lighting
     * across seamless region borders, with optional feathered silhouette shells and smooth vertex lighting.
     */
    public float[] buildVolumeRegion(int rx, int rz, int offX, int offZ, CloudSettings s,
                                     int lodStep, float sunX, float sunY, float sunZ) {
        int quality = s == null ? 2 : Math.max(0, Math.min(2, s.cloudQuality));
        float stepScale = lodStep <= 0 ? 0.5f : (lodStep == 1 ? 1.0f : 2.0f);
        int baseXZ = Math.max(1, s != null ? s.cellSizeXZ : 4);
        int baseYStep = Math.max(1, s != null ? s.cellSizeY : 4);
        int n = Math.max(1, Math.round(VOLUME_REGION_CELLS / stepScale));
        float cs = baseXZ * stepScale;
        float cy = baseYStep * stepScale;
        int aoStepCells = Math.max(1, Math.round(AO_OFFSET_BLOCKS / cs));
        // Halo must cover aoStepCells (±8 blocks) + 1 neighbor for exposed-face culling.
        int pad = Math.max(2, aoStepCells);
        int w = n + pad * 2;
        int layers = (int) Math.ceil(MAX_CLOUD_HEIGHT / cy);

        float originX = (rx * (long) VOLUME_REGION_CELLS + offX) * (float) baseXZ;
        float originZ = (rz * (long) VOLUME_REGION_CELLS + offZ) * (float) baseXZ;
        float baseY = s != null ? s.baseY : 192f;
        float shellBand = quality >= 2 ? 0.095f : (quality == 1 ? 0.075f : 0.0f);

        float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
        if (sunLen < 1e-4f) {
            sunX = 0.35f;
            sunY = 0.85f;
            sunZ = 0.40f;
            sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
        }
        float sx = sunX / sunLen;
        float sy = sunY / sunLen;
        float sz = sunZ / sunLen;

        gatherEllipsoids(originX - pad * cs, originX + (n + pad) * cs,
                originZ - pad * cs, originZ + (n + pad) * cs, baseY);
        if (ellCount == 0) {
            return EMPTY;
        }

        int occSize = w * w * layers;
        if (occBuf.length < occSize) {
            occBuf = new byte[occSize];
            opacityBuf = new float[occSize];
            clusterHBuf = new float[occSize];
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
                    float dx = (worldX - ellEx[i]) * ellInvA[i];
                    float dz = (worldZ - ellEz[i]) * ellInvA[i];
                    if (dx * dx + dz * dz < MAX_ENVELOPE_SQ) {
                        if (colEllCount == colElls.length) {
                            colElls = Arrays.copyOf(colElls, colElls.length * 2);
                        }
                        colElls[colEllCount++] = i;
                        float bot = ellEy[i] - ellB[i] * MAX_ENVELOPE;
                        float top = ellEy[i] + ellB[i] * MAX_ENVELOPE;
                        if (bot < minY) minY = bot;
                        if (top > maxY) maxY = top;
                    }
                }
                if (colEllCount == 0 || maxY < baseY) {
                    continue;
                }

                double lift = 14.0 * vnoise(worldX / 40.0, 0.0, worldZ / 40.0);
                double floorY = baseY + lift;
                float colMinY = Math.max((float) floorY, minY);
                if (maxY < colMinY) {
                    continue;
                }
                int startLayer = Math.max(0, (int) Math.floor((colMinY - baseY) / cy));
                int topLayer = Math.min(layers, (int) Math.ceil((maxY - baseY) / cy));
                for (int y = startLayer; y < topLayer; y++) {
                    float worldY = baseY + (y + 0.5f) * cy;
                    if (worldY - baseY < lift) {
                        continue;
                    }
                    if (evaluateColumnPoint(worldX, worldY, worldZ)) {
                        int idx = index(gx, y, gz, w);
                        float botMargin = (worldY - baseY - (float) lift) * 0.012f;
                        float margin = Math.min(lastMargin, botMargin);
                        if (shellBand > 0f && margin < shellBand) {
                            occBuf[idx] = 2;
                            float t = clamp01(margin / shellBand);
                            opacityBuf[idx] = EDGE_MIN_OPACITY + (EDGE_OPACITY - EDGE_MIN_OPACITY) * t;
                        } else {
                            occBuf[idx] = 1;
                            opacityBuf[idx] = CORE_OPACITY;
                        }
                        clusterHBuf[idx] = lastClusterH;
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

        // Gather sun-side occluders so thick raymarch crosses tile borders seamlessly.
        float rayMinX = originX - pad * cs + Math.min(0f, sx * SUN_MARCH_REACH);
        float rayMaxX = originX + (n + pad) * cs + Math.max(0f, sx * SUN_MARCH_REACH);
        float rayMinZ = originZ - pad * cs + Math.min(0f, sz * SUN_MARCH_REACH);
        float rayMaxZ = originZ + (n + pad) * cs + Math.max(0f, sz * SUN_MARCH_REACH);
        gatherEllipsoids(rayMinX, rayMaxX, rayMinZ, rayMaxZ, baseY);

        int faceCount = 0;
        for (int y = 0; y < layers; y++) {
            float worldY = baseY + (y + 0.5f) * cy;
            for (int z = 0; z < n; z++) {
                int gz = z + pad;
                float worldZ = originZ + (z + 0.5f) * cs;
                for (int x = 0; x < n; x++) {
                    int gx = x + pad;
                    int idx = index(gx, y, gz, w);
                    byte occ = occBuf[idx];
                    if (occ == 0) {
                        continue;
                    }
                    int ef = exposedFacesForType(occBuf, occ, gx, y, gz, w, layers);
                    if (ef == 0) {
                        continue;
                    }
                    faceCount += ef;
                    float worldX = originX + (x + 0.5f) * cs;

                    // 1. thick = filled samples at cell + sun * 2k cells (8k blocks), k = 1..8
                    float thick = marchSunTransmittance(
                            worldX, worldY, worldZ, sx, sy, sz,
                            originX, originZ, baseY, cs, cy, n, pad, w, layers);

                    // 2. ao = filled fraction of the 8 diagonal samples 2 base cells (8 blocks) away
                    int aoHits = 0;
                    for (int az = -aoStepCells; az <= aoStepCells; az += aoStepCells * 2) {
                        int szIdx = gz + az;
                        for (int ay = -aoStepCells; ay <= aoStepCells; ay += aoStepCells * 2) {
                            int syIdx = y + ay;
                            if (syIdx < 0 || syIdx >= layers) continue;
                            for (int ax = -aoStepCells; ax <= aoStepCells; ax += aoStepCells * 2) {
                                int sxIdx = gx + ax;
                                if (occBuf[index(sxIdx, syIdx, szIdx, w)] != 0) {
                                    aoHits++;
                                }
                            }
                        }
                    }
                    float ao = aoHits / 8.0f;

                    // 3. hn = clamp((cell.y * 4) / H, 0, 1)
                    float hn = clamp01((worldY - baseY - 0.5f * cy) / clusterHBuf[idx]);

                    // 4. lit = clamp(0.54*exp(-0.30*thick) + 0.28*hn + 0.28*(1-ao), 0, 1)
                    float sunlit = (float) Math.exp(-0.30 * thick);
                    rawLightBuf[idx] = clamp01(0.54f * sunlit + 0.28f * hn + 0.28f * (1f - ao));
                }
            }
        }

        if (faceCount == 0) {
            return EMPTY;
        }

        float[] out = new float[faceCount * CloudEngine.VOLUME_FLOATS_PER_QUAD];
        int quads = emitGreedyVolumeFaces(occBuf, opacityBuf, rawLightBuf, n, pad, w, layers, cs, cy, baseY, quality >= 1, out);
        return quads == 0 ? EMPTY
                : (quads == faceCount ? out : Arrays.copyOf(out, quads * CloudEngine.VOLUME_FLOATS_PER_QUAD));
    }

    /**
     * Counts filled samples at cell + sun * 2k cells (8k blocks) for k = 1..8,
     * reading the local padded tile grid in O(1) when in-bounds and evaluating exact
     * world-space cloud cells when crossing a tile border.
     */
    private float marchSunTransmittance(float wx, float wy, float wz,
                                        float sx, float sy, float sz,
                                        float originX, float originZ, float baseY,
                                        float cs, float cy, int n, int pad, int w, int layers) {
        float thick = 0f;
        for (int k = 1; k <= SUN_STEPS; k++) {
            float d = SUN_STEP_BLOCKS * k;
            float px = wx + sx * d;
            float py = wy + sy * d;
            float pz = wz + sz * d;
            if (py < baseY || py >= baseY + MAX_CLOUD_HEIGHT) {
                continue;
            }
            int lx = floor((px - originX) / cs);
            int ly = floor((py - baseY) / cy);
            int lz = floor((pz - originZ) / cs);
            if (lx >= -pad && lx < n + pad && lz >= -pad && lz < n + pad && ly >= 0 && ly < layers) {
                if (occBuf[index(lx + pad, ly, lz + pad, w)] != 0) {
                    thick += 1.0f;
                }
            } else {
                float qx = (floor(px / CELL_SIZE) + 0.5f) * CELL_SIZE;
                float qy = baseY + (floor((py - baseY) / CELL_SIZE) + 0.5f) * CELL_SIZE;
                float qz = (floor(pz / CELL_SIZE) + 0.5f) * CELL_SIZE;
                if (isPointInsideEllipsoids(qx, qy, qz, baseY)) {
                    thick += 1.0f;
                }
            }
        }
        return thick;
    }

    /**
     * Emits exposed faces (core occ=1 faces plus optional translucent feathered shell occ=2 faces),
     * greedily merging adjacent coplanar faces with matching type/opacity and light within MERGE_LIGHT_TOL,
     * and smoothing per-vertex lighting across shared grid corners.
     */
    private int emitGreedyVolumeFaces(byte[] occupied, float[] opacities, float[] voxelLight,
                                      int n, int pad, int w, int layers,
                                      float cs, float cy, float baseY, boolean smoothLighting, float[] out) {
        int quads = 0;
        int maxSpanXZ = Math.max(4, Math.round(32f / cs));
        int maxSpanY = Math.max(4, Math.round(32f / cy));
        int sliceCells = Math.max(n * n, n * layers);
        int cornerCells = (Math.max(n, layers) + 1) * (n + 1);
        if (sliceMaskBuf.length < sliceCells) {
            sliceMaskBuf = new byte[sliceCells];
            sliceLightBuf = new float[sliceCells];
            sliceOpacityBuf = new float[sliceCells];
        }
        if (sliceCornerLightBuf.length < cornerCells) {
            sliceCornerLightBuf = new float[cornerCells];
        }
        byte[] mask = sliceMaskBuf;
        float[] lights = sliceLightBuf;
        float[] sliceOpacities = sliceOpacityBuf;
        float[] corners = sliceCornerLightBuf;

        // +Y (top, face 0) and -Y (bottom, face 1 -> lit *= 0.68 for deeper shaded undersides)
        for (int dir = 0; dir < 2; dir++) {
            int dy = dir == 0 ? 1 : -1;
            int faceIdx = dir == 0 ? FACE_TOP : FACE_BOTTOM;
            float faceMul = dir == 0 ? 1.0f : 0.68f;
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
                        int cell = row + x;
                        byte occ = occupied[vIdx];
                        if (isFaceVisible(occ, occupied, gx, ny, gz, w, layers)) {
                            mask[cell] = occ;
                            lights[cell] = voxelLight[vIdx] * faceMul;
                            sliceOpacities[cell] = opacities[vIdx];
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                if (smoothLighting) {
                    computeCornerLights(mask, lights, n, n, corners);
                }
                float planeY = baseY + cyPlane * cy;
                for (int z = 0; z < n; z++) {
                    for (int x = 0; x < n; x++) {
                        int startCell = z * n + x;
                        byte refType = mask[startCell];
                        if (refType == 0) {
                            continue;
                        }
                        float refLit = lights[startCell];
                        float refOp = sliceOpacities[startCell];
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && canMerge(mask, lights, sliceOpacities, z * n + x + rw, refType, refLit, refOp)) {
                            rw++;
                        }
                        int rh = 1;
                        growZ:
                        while (z + rh < n && rh < maxSpanXZ) {
                            int rRow = (z + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (!canMerge(mask, lights, sliceOpacities, rRow + x + kx, refType, refLit, refOp)) {
                                    break growZ;
                                }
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
                        int cw = n + 1;
                        float l00 = smoothLighting ? corners[z * cw + x] : refLit;
                        float l10 = smoothLighting ? corners[z * cw + (x + rw)] : refLit;
                        float l11 = smoothLighting ? corners[(z + rh) * cw + (x + rw)] : refLit;
                        float l01 = smoothLighting ? corners[(z + rh) * cw + x] : refLit;
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    x0, planeY, z0, x1, planeY, z0,
                                    x1, planeY, z1, x0, planeY, z1,
                                    faceIdx, refOp, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    x0, planeY, z0, x0, planeY, z1,
                                    x1, planeY, z1, x1, planeY, z0,
                                    faceIdx, refOp, l00, l01, l11, l10);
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
                        int cell = row + z;
                        byte occ = occupied[vIdx];
                        if (isFaceVisible(occ, occupied, nx, y, gz, w, layers)) {
                            mask[cell] = occ;
                            lights[cell] = voxelLight[vIdx];
                            sliceOpacities[cell] = opacities[vIdx];
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                if (smoothLighting) {
                    computeCornerLights(mask, lights, n, layers, corners);
                }
                float planeX = cxPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int z = 0; z < n; z++) {
                        int startCell = y * n + z;
                        byte refType = mask[startCell];
                        if (refType == 0) {
                            continue;
                        }
                        float refLit = lights[startCell];
                        float refOp = sliceOpacities[startCell];
                        int rw = 1;
                        while (z + rw < n && rw < maxSpanXZ && canMerge(mask, lights, sliceOpacities, y * n + z + rw, refType, refLit, refOp)) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kz = 0; kz < rw; kz++) {
                                if (!canMerge(mask, lights, sliceOpacities, rRow + z + kz, refType, refLit, refOp)) {
                                    break growY;
                                }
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
                        int cw = n + 1;
                        float l00 = smoothLighting ? corners[y * cw + z] : refLit;
                        float l10 = smoothLighting ? corners[y * cw + (z + rw)] : refLit;
                        float l11 = smoothLighting ? corners[(y + rh) * cw + (z + rw)] : refLit;
                        float l01 = smoothLighting ? corners[(y + rh) * cw + z] : refLit;
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    planeX, y0, z0, planeX, y0, z1,
                                    planeX, y1, z1, planeX, y1, z0,
                                    faceIdx, refOp, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    planeX, y0, z0, planeX, y1, z0,
                                    planeX, y1, z1, planeX, y0, z1,
                                    faceIdx, refOp, l00, l01, l11, l10);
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
                        int cell = row + x;
                        byte occ = occupied[vIdx];
                        if (isFaceVisible(occ, occupied, gx, y, nz, w, layers)) {
                            mask[cell] = occ;
                            lights[cell] = voxelLight[vIdx];
                            sliceOpacities[cell] = opacities[vIdx];
                            any = true;
                        } else {
                            mask[cell] = 0;
                        }
                    }
                }
                if (!any) {
                    continue;
                }
                if (smoothLighting) {
                    computeCornerLights(mask, lights, n, layers, corners);
                }
                float planeZ = czPlane * cs;
                for (int y = 0; y < layers; y++) {
                    for (int x = 0; x < n; x++) {
                        int startCell = y * n + x;
                        byte refType = mask[startCell];
                        if (refType == 0) {
                            continue;
                        }
                        float refLit = lights[startCell];
                        float refOp = sliceOpacities[startCell];
                        int rw = 1;
                        while (x + rw < n && rw < maxSpanXZ && canMerge(mask, lights, sliceOpacities, y * n + x + rw, refType, refLit, refOp)) {
                            rw++;
                        }
                        int rh = 1;
                        growY:
                        while (y + rh < layers && rh < maxSpanY) {
                            int rRow = (y + rh) * n;
                            for (int kx = 0; kx < rw; kx++) {
                                if (!canMerge(mask, lights, sliceOpacities, rRow + x + kx, refType, refLit, refOp)) {
                                    break growY;
                                }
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
                        int cw = n + 1;
                        float l00 = smoothLighting ? corners[y * cw + x] : refLit;
                        float l10 = smoothLighting ? corners[y * cw + (x + rw)] : refLit;
                        float l11 = smoothLighting ? corners[(y + rh) * cw + (x + rw)] : refLit;
                        float l01 = smoothLighting ? corners[(y + rh) * cw + x] : refLit;
                        if (dir == 0) {
                            quads = pushVolume(out, quads,
                                    x0, y0, planeZ, x1, y0, planeZ,
                                    x1, y1, planeZ, x0, y1, planeZ,
                                    faceIdx, refOp, l00, l10, l11, l01);
                        } else {
                            quads = pushVolume(out, quads,
                                    x0, y0, planeZ, x0, y1, planeZ,
                                    x1, y1, planeZ, x1, y0, planeZ,
                                    faceIdx, refOp, l00, l01, l11, l10);
                        }
                    }
                }
            }
        }

        return quads;
    }

    private static boolean canMerge(byte[] mask, float[] lights, float[] opacities,
                                    int cell, byte refType, float refLit, float refOp) {
        if (mask[cell] != refType) {
            return false;
        }
        if (Math.abs(lights[cell] - refLit) > MERGE_LIGHT_TOL) {
            return false;
        }
        return refType == 1 || Math.abs(opacities[cell] - refOp) <= 0.05f;
    }

    private static void computeCornerLights(byte[] mask, float[] lights, int uSize, int vSize, float[] outCorners) {
        int cw = uSize + 1;
        for (int cv = 0; cv <= vSize; cv++) {
            for (int cu = 0; cu <= uSize; cu++) {
                float sum = 0f;
                int count = 0;
                for (int dv = -1; dv <= 0; dv++) {
                    int vv = cv + dv;
                    if (vv < 0 || vv >= vSize) continue;
                    int row = vv * uSize;
                    for (int du = -1; du <= 0; du++) {
                        int uu = cu + du;
                        if (uu < 0 || uu >= uSize) continue;
                        int idx = row + uu;
                        if (mask[idx] != 0) {
                            sum += lights[idx];
                            count++;
                        }
                    }
                }
                outCorners[cv * cw + cu] = count > 0 ? sum / count : 0.8f;
            }
        }
    }

    private static boolean isFaceVisible(byte occ, byte[] occupied, int nx, int ny, int nz, int w, int layers) {
        if (occ == 0) {
            return false;
        }
        byte nOcc = neighborOcc(occupied, nx, ny, nz, w, layers);
        if (occ == 1) {
            return nOcc != 1; // Solid core exposes faces against both air and translucent outer shell
        }
        return nOcc == 0; // Feathered outer shell only exposes outer air boundary
    }

    private static int exposedFacesForType(byte[] occupied, byte occ, int x, int y, int z, int w, int layers) {
        int count = 0;
        if (isFaceVisible(occ, occupied, x, y + 1, z, w, layers)) count++;
        if (isFaceVisible(occ, occupied, x, y - 1, z, w, layers)) count++;
        if (isFaceVisible(occ, occupied, x + 1, y, z, w, layers)) count++;
        if (isFaceVisible(occ, occupied, x - 1, y, z, w, layers)) count++;
        if (isFaceVisible(occ, occupied, x, y, z + 1, w, layers)) count++;
        if (isFaceVisible(occ, occupied, x, y, z - 1, w, layers)) count++;
        return count;
    }

    private static byte neighborOcc(byte[] occupied, int x, int y, int z, int w, int layers) {
        if (x < 0 || x >= w || z < 0 || z >= w || y < 0 || y >= layers) {
            return 0;
        }
        return occupied[index(x, y, z, w)];
    }

    /** Direct world-coordinate fill query matching cloud_reference.py for any point. */
    public boolean isFilledWorld(float wx, float wy, float wz, float baseY) {
        if (wy < baseY || wy >= baseY + MAX_CLOUD_HEIGHT) {
            return false;
        }
        gatherEllipsoids(wx - CELL_SIZE, wx + CELL_SIZE, wz - CELL_SIZE, wz + CELL_SIZE, baseY);
        return isPointInsideEllipsoids(wx, wy, wz, baseY);
    }

    /** Estimates percentage of sky columns occupied by clouds over a 2560x2560 area (N=640). */
    public float measureSkyCoverPercent(CloudSettings s) {
        int layers = Math.max(1, (int) Math.ceil(MAX_CLOUD_HEIGHT / (float) Math.max(1, s.cellSizeY)));
        float cy = Math.max(1, s.cellSizeY);
        float baseY = s.baseY;
        gatherEllipsoids(-1280f, 1280f, -1280f, 1280f, baseY);

        int total = 0;
        int covered = 0;
        for (int gz = -40; gz < 40; gz++) {
            float worldZ = (gz + 0.5f) * 32f;
            for (int gx = -40; gx < 40; gx++) {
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

    /** Collects all ellipsoids (5 base + 5 domes + 90 bumps) from neighbouring grid squares. */
    private void gatherEllipsoids(float minX, float maxX, float minZ, float maxZ, float baseY) {
        ellCount = 0;
        int gx0 = floor((minX - CLUSTER_GATHER_PAD) / CLUSTER_GRID);
        int gx1 = floor((maxX + CLUSTER_GATHER_PAD) / CLUSTER_GRID);
        int gz0 = floor((minZ - CLUSTER_GATHER_PAD) / CLUSTER_GRID);
        int gz1 = floor((maxZ + CLUSTER_GATHER_PAD) / CLUSTER_GRID);

        for (int gz = gz0; gz <= gz1; gz++) {
            for (int gx = gx0; gx <= gx1; gx++) {
                emitClusterEllipsoids(gx, gz, baseY, minX, maxX, minZ, maxZ);
            }
        }
    }

    /** Exact port of cloud_reference.py cluster(i, j). */
    private void emitClusterEllipsoids(int gx, int gz, float baseY,
                                       float boxMinX, float boxMaxX,
                                       float boxMinZ, float boxMaxZ) {
        if (h01(gx, gz, 0) >= 0.85f) {
            return;
        }
        double cx = (gx + 0.5 + 0.6 * (h01(gx, gz, 1) - 0.5)) * CLUSTER_GRID;
        double cz = (gz + 0.5 + 0.6 * (h01(gx, gz, 2) - 0.5)) * CLUSTER_GRID;
        if (cx + MAX_CLUSTER_REACH < boxMinX || cx - MAX_CLUSTER_REACH > boxMaxX
                || cz + MAX_CLUSTER_REACH < boxMinZ || cz - MAX_CLUSTER_REACH > boxMaxZ) {
            return;
        }

        double sr = h01(gx, gz, 3);
        double s = 0.65 + 0.75 * sr * sr;
        double R = 138.0 * s;
        double H = 140.0 * s;

        int seq = 10;
        double[] bx = new double[10];
        double[] by = new double[10];
        double[] bz = new double[10];
        double[] ba = new double[10];
        double[] bb = new double[10];

        // 5 base ellipsoids
        for (int k = 0; k < 5; k++) {
            double u0 = h01(gx, gz, ++seq);
            double u1 = h01(gx, gz, ++seq);
            double u2 = h01(gx, gz, ++seq);
            double t = 2.0 * Math.PI * (k + u0 * 0.5) / 5.0;
            double d = 0.55 * R * Math.sqrt(u1);
            double a = R * (0.40 + 0.15 * u2);
            bx[k] = cx + d * Math.cos(t);
            by[k] = baseY + 0.12 * H;
            bz[k] = cz + d * Math.sin(t);
            ba[k] = a;
            bb[k] = 0.38 * H;
            addEllipsoid((float) bx[k], (float) by[k], (float) bz[k],
                    (float) ba[k], (float) bb[k], (float) H,
                    boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }

        // 5 dome ellipsoids
        for (int k = 0; k < 5; k++) {
            double u0 = h01(gx, gz, ++seq);
            double u1 = h01(gx, gz, ++seq);
            double u2 = h01(gx, gz, ++seq);
            double u3 = h01(gx, gz, ++seq);
            double t = 2.0 * Math.PI * u0;
            double d = 0.45 * R * u1;
            double a = R * (0.24 + 0.16 * u2);
            double y = baseY + H * (0.35 + 0.40 * u3) * (1.0 - 0.3 * d / R);
            double b = Math.min(0.85 * a, 0.45 * H);
            int idx = 5 + k;
            bx[idx] = cx + d * Math.cos(t);
            by[idx] = y;
            bz[idx] = cz + d * Math.sin(t);
            ba[idx] = a;
            bb[idx] = b;
            addEllipsoid((float) bx[idx], (float) by[idx], (float) bz[idx],
                    (float) ba[idx], (float) bb[idx], (float) H,
                    boxMinX, boxMaxX, boxMinZ, boxMaxZ);
        }

        // 9 cauliflower bumps on each of the 10 big ellipsoids
        for (int m = 0; m < 10; m++) {
            double x = bx[m], y = by[m], z = bz[m], a = ba[m], b = bb[m];
            for (int k = 0; k < 9; k++) {
                double dy = h01(gx, gz, ++seq);
                double t = 2.0 * Math.PI * h01(gx, gz, ++seq);
                double u2 = h01(gx, gz, ++seq);
                double q = Math.sqrt(1.0 - dy * dy);
                double r = a * (0.22 + 0.14 * u2);
                addEllipsoid(
                        (float) (x + 0.92 * a * q * Math.cos(t)),
                        (float) (y + 0.92 * b * dy),
                        (float) (z + 0.92 * a * q * Math.sin(t)),
                        (float) r, (float) (r * 0.85), (float) H,
                        boxMinX, boxMaxX, boxMinZ, boxMaxZ);
            }
        }
    }

    private void addEllipsoid(float ex, float ey, float ez, float a, float b, float clusterH,
                              float boxMinX, float boxMaxX, float boxMinZ, float boxMaxZ) {
        if (ex + a * MAX_ENVELOPE < boxMinX || ex - a * MAX_ENVELOPE > boxMaxX
                || ez + a * MAX_ENVELOPE < boxMinZ || ez - a * MAX_ENVELOPE > boxMaxZ) {
            return;
        }
        if (ellCount >= ellEx.length) {
            int next = ellEx.length * 2;
            ellEx = Arrays.copyOf(ellEx, next);
            ellEy = Arrays.copyOf(ellEy, next);
            ellEz = Arrays.copyOf(ellEz, next);
            ellA = Arrays.copyOf(ellA, next);
            ellB = Arrays.copyOf(ellB, next);
            ellInvA = Arrays.copyOf(ellInvA, next);
            ellInvB = Arrays.copyOf(ellInvB, next);
            ellClusterH = Arrays.copyOf(ellClusterH, next);
        }
        int i = ellCount++;
        ellEx[i] = ex;
        ellEy[i] = ey;
        ellEz[i] = ez;
        ellA[i] = a;
        ellB[i] = b;
        ellInvA[i] = 1f / a;
        ellInvB[i] = 1f / b;
        ellClusterH[i] = clusterH;
    }

    /** Evaluates pre-filtered column ellipsoids against exact fbm threshold (lift checked by caller). */
    private boolean evaluateColumnPoint(float wx, float wy, float wz) {
        float minD2 = 1e9f;
        int bestIdx = -1;
        for (int c = 0; c < colEllCount; c++) {
            int i = colElls[c];
            float dx = (wx - ellEx[i]) * ellInvA[i];
            float dy = (wy - ellEy[i]) * ellInvB[i];
            float dz = (wz - ellEz[i]) * ellInvA[i];
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < minD2) {
                minD2 = d2;
                bestIdx = i;
            }
        }
        if (bestIdx < 0 || minD2 >= MAX_ENVELOPE_SQ) {
            return false;
        }
        lastClusterH = ellClusterH[bestIdx];
        if (minD2 < MIN_ENVELOPE_SQ) {
            lastMargin = 0.40f;
            return true;
        }
        double d = Math.sqrt(minD2);
        double w = fbm(wx, wy, wz);
        double threshold = 1.0 + 0.8 * (w - 0.5);
        if (d < threshold) {
            lastMargin = (float) (threshold - d);
            return true;
        }
        return false;
    }

    /** Full world-space shape test over all gathered ellipsoids: d < 1 + 0.8*(w - 0.5) and y-base >= lift. */
    private boolean isPointInsideEllipsoids(float wx, float wy, float wz, float baseY) {
        if (wy < baseY || wy >= baseY + MAX_CLOUD_HEIGHT) {
            return false;
        }
        float minD2 = 1e9f;
        for (int i = 0; i < ellCount; i++) {
            float dx = (wx - ellEx[i]) * ellInvA[i];
            float dy = (wy - ellEy[i]) * ellInvB[i];
            float dz = (wz - ellEz[i]) * ellInvA[i];
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < minD2) {
                minD2 = d2;
            }
        }
        if (minD2 >= MAX_ENVELOPE_SQ) {
            return false;
        }
        double lift = 14.0 * vnoise(wx / 40.0, 0.0, wz / 40.0);
        if (wy - baseY < lift) {
            return false;
        }
        if (minD2 < MIN_ENVELOPE_SQ) {
            return true;
        }
        double d = Math.sqrt(minD2);
        double w = fbm(wx, wy, wz);
        return d < 1.0 + 0.8 * (w - 0.5);
    }

    /** Exact port of h01(i, j, k) using 32-bit int overflow and unsigned >>> shifts. */
    private float h01(int i, int j, int k) {
        int x = i * 374761393 + j * 668265263 + k * 1274126177 + volumeSeed * 1103515245;
        x = (x ^ (x >>> 13)) * 1274126177;
        return ((x ^ (x >>> 16)) & 0xFFFFFF) / 16777216.0f;
    }

    /** Exact port of r(a, b, c) inside vnoise using 32-bit int overflow and unsigned >>> shifts. */
    private double rnoise(int a, int b, int c) {
        int n = a * 374761393 + b * 668265263 + c * 1442695041 + volumeSeed;
        n = (n ^ (n >>> 13)) * 1274126177;
        return ((n ^ (n >>> 16)) & 0xFFFF) / 65535.0;
    }

    /** Exact port of vnoise(x, y, z) using smoothstep u = t*t*(3-2*t). */
    private double vnoise(double x, double y, double z) {
        int xi = (int) Math.floor(x);
        int yi = (int) Math.floor(y);
        int zi = (int) Math.floor(z);
        double fx = x - xi;
        double fy = y - yi;
        double fz = z - zi;
        double u = fx * fx * (3.0 - 2.0 * fx);
        double v = fy * fy * (3.0 - 2.0 * fy);
        double w = fz * fz * (3.0 - 2.0 * fz);

        double c000 = rnoise(xi, yi, zi);
        double c100 = rnoise(xi + 1, yi, zi);
        double c010 = rnoise(xi, yi + 1, zi);
        double c110 = rnoise(xi + 1, yi + 1, zi);
        double c001 = rnoise(xi, yi, zi + 1);
        double c101 = rnoise(xi + 1, yi, zi + 1);
        double c011 = rnoise(xi, yi + 1, zi + 1);
        double c111 = rnoise(xi + 1, yi + 1, zi + 1);

        double x00 = c000 + (c100 - c000) * u;
        double x10 = c010 + (c110 - c010) * u;
        double x01 = c001 + (c101 - c001) * u;
        double x11 = c011 + (c111 - c011) * u;
        double y0 = x00 + (x10 - x00) * v;
        double y1 = x01 + (x11 - x01) * v;
        return y0 + (y1 - y0) * w;
    }

    /** Exact port of fbm(x, y, z) at scales 32, 16, 8. */
    private double fbm(double x, double y, double z) {
        return (vnoise(x / 32.0, y / 32.0, z / 32.0)
                + 0.5 * vnoise(x / 16.0, y / 16.0, z / 16.0)
                + 0.25 * vnoise(x / 8.0, y / 8.0, z / 8.0)) / 1.75;
    }

    private static int floor(float value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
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
