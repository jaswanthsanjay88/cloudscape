package com.cloudscape.common;

import java.util.Arrays;

/**
 * Exact Java replica of CreateSky's cloud generation and lighting math
 * (noise.glsl + cloud_shape.glsl + light.fsh), meshed into greedy voxel quads
 * with optional smooth feathered edge shells across seamless region borders.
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

    /** Dense core is 100% opaque; soft feathered outer wisps blend gently around 58%-88% opacity. */
    public static final float CORE_OPACITY = 1.00f;
    public static final float EDGE_OPACITY = 0.88f;
    private static final float EDGE_MIN_OPACITY = 0.58f;

    /** CreateSky voxel shape, optical-depth & meshing constants. */
    private static final float CELL_SIZE = 4f;
    private static final float SOLID = 0.05f;
    private static final int MAX_DOMES = 6;
    private static final float LIGHT_ABSORPTION = 0.12f;
    private static final int SUN_STEPS = 9;
    private static final int SKY_STEPS = 6;
    private static final float AO_OFFSET_BLOCKS = 8f;
    /** Tiny tangent overlap on merged quads to prevent sub-pixel T-junction cracks. */
    private static final float EDGE_EPS = 0.002f;
    /** Tight light tolerance when greedily merging adjacent coplanar faces. */
    private static final float MERGE_LIGHT_TOL = 0.014f;

    private static final float[] SIN_LUT = new float[1024];
    private static final float[] COS_LUT = new float[1024];
    private static final float TWO_PI = 6.283185307179586f;

    static {
        for (int i = 0; i < 1024; i++) {
            double a = i * (TWO_PI / 1024.0);
            SIN_LUT[i] = (float) Math.sin(a);
            COS_LUT[i] = (float) Math.cos(a);
        }
    }

    /** Fast bilinear/linear lookup for sin/cos (matches CreateSky trig precision cleanly with zero overhead). */
    private static float fastSin(float angle) {
        return SIN_LUT[((int) (angle * (1024.0f / TWO_PI))) & 1023];
    }

    private static float fastCos(float angle) {
        return COS_LUT[((int) (angle * (1024.0f / TWO_PI))) & 1023];
    }

    private final Noise2D noise = new Noise2D(DEFAULT_SEED);
    private int volumeSeed = DEFAULT_SEED;

    /** Per-column superellipse dome slots populated by setupColumn (matching cloud_shape.glsl). */
    private final float[] domeR = new float[MAX_DOMES];
    private final float[] domeRPow = new float[MAX_DOMES];
    private final float[] domeSize = new float[MAX_DOMES];
    private final float[] domeHeight = new float[MAX_DOMES];
    private final float[] domeBase = new float[MAX_DOMES];
    private final float[] domeShape = new float[MAX_DOMES];
    private final float[] domeInvShape = new float[MAX_DOMES];
    private final float[] domeAmp = new float[MAX_DOMES];
    private final float[] domeWMix = new float[MAX_DOMES];
    private int domeCount;
    private float deckTop;
    private float deckBase;
    private int sunCacheStamp = 1;
    private static final int SUN_COL_CACHE_SIZE = 256;
    private static final int SUN_COL_CACHE_MASK = SUN_COL_CACHE_SIZE - 1;
    private final long[] sunColKeys = new long[SUN_COL_CACHE_SIZE];
    private final int[] sunColStamps = new int[SUN_COL_CACHE_SIZE];
    private final byte[] sunColCount = new byte[SUN_COL_CACHE_SIZE];
    private final float[] sunColDeckTop = new float[SUN_COL_CACHE_SIZE];
    private final float[] sunColDeckBase = new float[SUN_COL_CACHE_SIZE];
    private final float[] sunColDomeRPow = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeSize = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeHeight = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeBase = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeShape = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeInvShape = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];
    private final float[] sunColDomeAmp = new float[SUN_COL_CACHE_SIZE * MAX_DOMES];

    /** Reusable thread-local buffers for volumetric density, occupancy, edge opacity, lighting, and slice AO. */
    private final float[] colEnv = new float[MAX_DOMES];
    private final float[] colAmp = new float[MAX_DOMES];
    /** 4-octave lossless 27-neighbor feature-point cache for worley3 inside the y column loop. */
    private final int[] worleyLastCx = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
    private final int[] worleyLastCy = new int[4];
    private final int[] worleyLastCz = new int[4];
    private final int[] worleyLastSeed = new int[4];
    private final float[] worleyPtsX = new float[4 * 27];
    private final float[] worleyPtsY = new float[4 * 27];
    private final float[] worleyPtsZ = new float[4 * 27];
    private byte[] occBuf = new byte[0];
    private float[] densityBuf = new float[0];
    private float[] opacityBuf = new float[0];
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
     * 1 = 4-block standard, 2 = 8-block far LOD) matching CreateSky's cloud_shape.glsl
     * and light.fsh math across seamless region borders.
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
        float thickness = MAX_CLOUD_HEIGHT;
        int aoStepCells = Math.max(2, Math.round(AO_OFFSET_BLOCKS / cs));
        // Halo >= 5 cells covers CreateSky's 4.5-cell openness neighborhood + border face culling.
        int pad = Math.max(5, aoStepCells);
        int w = n + pad * 2;
        int layers = (int) Math.ceil(thickness / cy);

        float originX = (rx * (long) VOLUME_REGION_CELLS + offX) * (float) baseXZ;
        float originZ = (rz * (long) VOLUME_REGION_CELLS + offZ) * (float) baseXZ;
        float baseY = s != null ? s.baseY : 192f;
        float coverage = s != null ? clamp01(1.05f - s.density) : 0.50f;
        float shellDensityMax = quality >= 2 ? 0.24f : (quality == 1 ? 0.16f : 0f);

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
        // CreateSky's bakeDir clamps y >= 0.09f so low sun never marches horizontally to infinity.
        float bsy = Math.max(0.09f, sy);
        float bLen = (float) Math.sqrt(sx * sx + bsy * bsy + sz * sz);
        float bsx = sx / bLen;
        bsy /= bLen;
        float bsz = sz / bLen;

        int occSize = w * w * layers;
        sunCacheStamp++;
        if (sunCacheStamp == Integer.MAX_VALUE) {
            Arrays.fill(sunColStamps, 0);
            sunCacheStamp = 1;
        }
        if (occBuf.length < occSize) {
            occBuf = new byte[occSize];
            densityBuf = new float[occSize];
            opacityBuf = new float[occSize];
            rawLightBuf = new float[occSize];
        } else {
            Arrays.fill(occBuf, 0, occSize, (byte) 0);
            Arrays.fill(densityBuf, 0, occSize, 0f);
        }

        boolean anyOccupied = false;
        for (int z = -pad; z < n + pad; z++) {
            float worldZ = originZ + (z + 0.5f) * cs;
            int gz = z + pad;
            for (int x = -pad; x < n + pad; x++) {
                float worldX = originX + (x + 0.5f) * cs;
                int gx = x + pad;

                setupColumn(worldX, worldZ, coverage, thickness);
                if (domeCount == 0 && deckTop <= 0f) {
                    continue;
                }

                float colMinY = deckTop > 0f ? Math.max(0f, deckBase - 12f) : thickness;
                float colMaxY = deckTop > 0f ? Math.min(thickness, deckTop + 24f) : 0f;
                for (int i = 0; i < domeCount; i++) {
                    float bot = Math.max(0f, domeBase[i] - 10f);
                    float top = Math.min(thickness, domeBase[i] + domeHeight[i] * 1.25f + 10f);
                    if (bot < colMinY) colMinY = bot;
                    if (top > colMaxY) colMaxY = top;
                }
                int startY = Math.max(0, floor(colMinY / cy));
                int endY = Math.min(layers, (int) Math.ceil(colMaxY / cy));

                for (int y = startY; y < endY; y++) {
                    float relY = (y + 0.5f) * cy;
                    float d = evalColumnDensity(worldX, relY, worldZ, thickness);
                    if (d <= 0f) {
                        continue;
                    }
                    int idx = index(gx, y, gz, w);
                    densityBuf[idx] = d;
                    if (d >= SOLID) {
                        if (shellDensityMax > 0f && d < shellDensityMax) {
                            occBuf[idx] = 2;
                            float t = clamp01((d - SOLID) / Math.max(1e-4f, shellDensityMax - SOLID));
                            opacityBuf[idx] = EDGE_MIN_OPACITY + (EDGE_OPACITY - EDGE_MIN_OPACITY) * t;
                        } else {
                            occBuf[idx] = 1;
                            opacityBuf[idx] = CORE_OPACITY;
                        }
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
            float relY = (y + 0.5f) * cy;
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

                    // 1. CreateSky light.fsh: 9 geometric sun-transmittance steps (in block cells).
                    float tau = marchSunTransmittance(
                            gx, y, gz, worldX, relY, worldZ, bsx, bsy, bsz,
                            cs, cy, w, layers, coverage, thickness);
                    float sun = 0.65f * (float) Math.exp(-tau * LIGHT_ABSORPTION)
                            + 0.35f * (float) Math.exp(-0.08f * tau * LIGHT_ABSORPTION);

                    // 2. CreateSky light.fsh: 6 upward sky-occlusion steps.
                    float tauUp = 0f;
                    float ty = 0.5f;
                    float upStep = 1.0f;
                    for (int k = 0; k < SKY_STEPS; k++) {
                        int syIdx = y + Math.round(ty + 0.5f * upStep);
                        if (syIdx >= layers) {
                            break;
                        }
                        if (syIdx >= 0) {
                            tauUp += densityBuf[index(gx, syIdx, gz, w)] * upStep;
                        }
                        ty += upStep;
                        upStep *= 1.5f;
                    }
                    float sky = (float) Math.exp(-tauUp * LIGHT_ABSORPTION * 0.18f);

                    // 3. CreateSky light.fsh: 12-sample local openness at radii 2.0 and 4.5 cells.
                    int around = 0;
                    for (int pass = 0; pass < 2; pass++) {
                        int r = Math.max(1, Math.round((pass == 0 ? 2.0f : 4.5f) / stepScale));
                        int rClamped = Math.min(r, pad);
                        if (isCellSolid(gx + rClamped, y, gz, w, layers)) around++;
                        if (isCellSolid(gx - rClamped, y, gz, w, layers)) around++;
                        if (isCellSolid(gx, y, gz + rClamped, w, layers)) around++;
                        if (isCellSolid(gx, y, gz - rClamped, w, layers)) around++;
                        if (isCellSolid(gx, y + r, gz, w, layers)) around++;
                        if (isCellSolid(gx, y - r, gz, w, layers)) around++;
                    }
                    float open = 1.0f - around / 12.0f;

                    // 4. CreateSky light.fsh micro-tone + bake output combined into [0..1] light scalar.
                    int wxCell = rx * VOLUME_REGION_CELLS + offX + x;
                    int wzCell = rz * VOLUME_REGION_CELLS + offZ + z;
                    float tone = hash01(floorDiv(wxCell, 3), floorDiv(y, 3), floorDiv(wzCell, 3)) * 0.6f
                            + hash01(wxCell, y, wzCell) * 0.4f - 0.5f;
                    sun = clamp01(sun * (1.0f + 0.24f * tone));
                    open = clamp01(open * 0.5f + tone * 0.5f + 0.5f);

                    float ambient = clamp01(((0.5f + 0.5f * sky) * (0.3f + 1.2f * open) - 0.15f) / 1.15f);
                    float direct = sun * sun;
                    float sMix = smoothstep(0.08f, 0.72f, sun);
                    rawLightBuf[idx] = clamp01(0.46f * ambient * (1f - sMix) + (0.52f + 0.48f * direct) * sMix);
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
     * Evaluates CreateSky's 9-step optical depth integral along bakeDir
     * (t = 1.2, stepLen = 1.2, *= 1.3 per step in cell units), reading the local
     * density buffer when in-bounds and evaluating world-space cloud density beyond tile borders.
     */
    private float marchSunTransmittance(int gx, int gy, int gz,
                                        float wx, float relY, float wz,
                                        float sx, float sy, float sz,
                                        float cs, float cy, int w, int layers,
                                        float coverage, float thickness) {
        float tau = 0f;
        float t = 1.2f;
        float stepLen = 1.2f;
        for (int k = 0; k < SUN_STEPS; k++) {
            float sampleDistCells = t + stepLen * 0.5f;
            float ox = sx * sampleDistCells;
            float oy = sy * sampleDistCells;
            float oz = sz * sampleDistCells;
            int ny = gy + Math.round(oy);
            if (ny < 0 || ny >= layers) {
                t += stepLen;
                stepLen *= 1.3f;
                continue;
            }
            int nx = gx + Math.round(ox);
            int nz = gz + Math.round(oz);
            float d;
            if (nx >= 0 && nx < w && nz >= 0 && nz < w) {
                d = densityBuf[index(nx, ny, nz, w)];
            } else {
                float px = wx + ox * cs;
                float py = relY + oy * cy;
                float pz = wz + oz * cs;
                d = sampleWorldDensity(px, py, pz, coverage, thickness);
            }
            tau += d * stepLen;
            t += stepLen;
            stepLen *= 1.3f;
        }
        return tau;
    }

    private boolean isCellSolid(int x, int y, int z, int w, int layers) {
        return x >= 0 && x < w && z >= 0 && z < w && y >= 0 && y < layers
                && densityBuf[index(x, y, z, w)] >= SOLID;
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

        // +Y (top, face 0) and -Y (bottom, face 1); renderer applies directional underside bias.
        for (int dir = 0; dir < 2; dir++) {
            int dy = dir == 0 ? 1 : -1;
            int faceIdx = dir == 0 ? FACE_TOP : FACE_BOTTOM;
            float faceMul = 1.0f;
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

    /** Direct world-coordinate fill query matching CreateSky's cloud_shape.glsl for any point. */
    public boolean isFilledWorld(float wx, float wy, float wz, float baseY) {
        if (wy < baseY || wy >= baseY + MAX_CLOUD_HEIGHT) {
            return false;
        }
        return sampleWorldDensity(wx, wy - baseY, wz, 0.50f, MAX_CLOUD_HEIGHT) >= SOLID;
    }

    /** Estimates percentage of sky columns occupied by clouds over a 2560x2560 area. */
    public float measureSkyCoverPercent(CloudSettings s) {
        float thickness = MAX_CLOUD_HEIGHT;
        int layers = Math.max(1, (int) Math.ceil(thickness / (float) Math.max(1, s.cellSizeY)));
        float cy = Math.max(1, s.cellSizeY);
        float coverage = clamp01(1.05f - s.density);

        int total = 0;
        int covered = 0;
        for (int gz = -40; gz < 40; gz++) {
            float worldZ = (gz + 0.5f) * 32f;
            for (int gx = -40; gx < 40; gx++) {
                float worldX = (gx + 0.5f) * 32f;
                total++;
                setupColumn(worldX, worldZ, coverage, thickness);
                if (domeCount == 0 && deckTop <= 0f) {
                    continue;
                }
                for (int y = 0; y < layers; y++) {
                    if (evalColumnDensity(worldX, (y + 0.5f) * cy, worldZ, thickness) >= SOLID) {
                        covered++;
                        break;
                    }
                }
            }
        }
        return total == 0 ? 0f : (covered * 100f / total);
    }

    private float sampleWorldDensity(float wx, float yRel, float wz, float coverage, float thickness) {
        if (yRel < 0f || yRel >= thickness) {
            return 0f;
        }
        int cx = floor(wx / 16f);
        int cz = floor(wz / 16f);
        long key = (((long) cx) << 32) ^ (cz & 0xFFFFFFFFL);
        int slot = ((cx * 73856093) ^ (cz * 19349663)) & SUN_COL_CACHE_MASK;
        if (sunColStamps[slot] != sunCacheStamp || sunColKeys[slot] != key) {
            setupColumn((cx + 0.5f) * 16f, (cz + 0.5f) * 16f, coverage, thickness);
            sunColStamps[slot] = sunCacheStamp;
            sunColKeys[slot] = key;
            sunColCount[slot] = (byte) domeCount;
            sunColDeckTop[slot] = deckTop;
            sunColDeckBase[slot] = deckBase;
            int base = slot * MAX_DOMES;
            for (int i = 0; i < domeCount; i++) {
                sunColDomeRPow[base + i] = domeRPow[i];
                sunColDomeSize[base + i] = domeSize[i];
                sunColDomeHeight[base + i] = domeHeight[i];
                sunColDomeBase[base + i] = domeBase[i];
                sunColDomeShape[base + i] = domeShape[i];
                sunColDomeInvShape[base + i] = domeInvShape[i];
                sunColDomeAmp[base + i] = domeAmp[i];
            }
        }
        int count = sunColCount[slot];
        float dTop = sunColDeckTop[slot];
        if (count == 0 && dTop <= 0f) {
            return 0f;
        }
        float topCap = (thickness - yRel) * 0.8f - 2.0f;
        if (topCap <= 0f) {
            return 0f;
        }
        float s = dTop > 0f
                ? Math.min(dTop - yRel, (yRel - sunColDeckBase[slot]) * 1.5f + 2.0f)
                : -1e3f;
        int base = slot * MAX_DOMES;
        for (int i = 0; i < count; i++) {
            int k = base + i;
            float rPow = sunColDomeRPow[k];
            if (rPow > 4.0f) {
                continue;
            }
            float h = Math.abs(yRel - sunColDomeBase[k]) / Math.max(sunColDomeHeight[k], 1e-4f);
            if (h > 1.45f) {
                continue;
            }
            float e = sunColDomeShape[k];
            float hPow = (e == 2.0f) ? (h * h) : fastPow(h, e);
            float sum = Math.max(1e-8f, rPow + hPow);
            float dist = (e == 2.0f) ? (float) Math.sqrt(sum) : fastPow(sum, sunColDomeInvShape[k]);
            float env = (1.0f - dist) * sunColDomeSize[k];
            float term = Math.min(env, (yRel - sunColDomeBase[k]) * 1.5f + 2.0f);
            if (term > s) {
                s = term;
            }
        }
        s = Math.min(s, topCap);
        return s <= 0f ? 0f : 0.12f + 0.88f * clamp01(s / 20.0f);
    }

    /** Exact port of cloud_shape.glsl setupColumn() with 3-tier superellipse scatter + stratiform deck. */
    private void setupColumn(float x, float z, float coverage, float thickness) {
        domeCount = 0;
        deckTop = -1f;
        deckBase = 0f;

        float weather = clamp01(fbm2(x / 2048f, z / 2048f, 32, 2, 11) * 0.5f + 0.5f);
        float cover = clamp01(coverage + (weather - 0.5f) * 0.7f);
        if (cover <= 0f) {
            return;
        }
        float tall = clamp01(fbm2(x / 1024f, z / 1024f, 64, 2, 13) * 0.6f + 0.6f);

        float warpX = fbm2(x / 256f, z / 256f, 256, 3, 21) * 56f;
        float warpZ = fbm2(x / 256f, z / 256f, 256, 3, 23) * 56f;
        float posX = x + warpX;
        float posZ = z + warpZ;
        float grow = 0.85f + 0.50f * cover;
        float maxHeight = Math.max(thickness - 36f, 16f);
        float reach = maxHeight * (0.5f + 0.5f * tall);

        scatter(posX, posZ, 512f, 128, 101, cover * 1.45f - 0.1f,
                90f * grow, 210f * grow, Math.min(100f, reach), reach, 16f, 3);
        scatter(posX, posZ, 256f, 256, 103, cover * 1.4f,
                40f * grow, 90f * grow, Math.min(36f, reach), Math.min(reach, 220f), 16f, 3);
        scatter(posX, posZ, 128f, 512, 107, cover * 1.1f,
                16f * grow, 38f * grow, 12f, 30f, 10f, 0);

        for (int i = 0; i < domeCount; i++) {
            float e = domeShape[i];
            float invE = 1.0f / e;
            domeInvShape[i] = invE;
            domeRPow[i] = (e == 2.0f) ? (domeR[i] * domeR[i]) : fastPow(domeR[i], e);
            domeAmp[i] = Math.max(8f, Math.min(64f, domeSize[i] * 0.65f));
            domeWMix[i] = clamp01((domeSize[i] - 20f) / 90f);
        }

        float deck = smoothstep(0.62f, 0.95f, cover);
        if (deck > 0f) {
            deckTop = deck * (24f + 56f * clamp01(fbm2(x / 128f, z / 128f, 512, 3, 29) * 0.5f + 0.5f));
            deckBase = deck * 22f * clamp01(fbm2(x / 256f, z / 256f, 256, 2, 31) * 0.7f + 0.5f);
        }
    }

    /** Exact port of cloud_shape.glsl scatter() placing elongated parent domes + satellite lobes. */
    private void scatter(float px, float pz, float cell, int period, int salt, float presence,
                         float minR, float maxR, float minH, float maxH, float maxBase, int shoulders) {
        int cx = floor(px / cell);
        int cz = floor(pz / cell);
        int mask = period - 1;
        for (int oz = -1; oz <= 1; oz++) {
            for (int ox = -1; ox <= 1; ox++) {
                int idx = cx + ox;
                int idz = cz + oz;
                int kx = idx & mask;
                int kz = idz & mask;

                int hA = hash3(kx, 0, kz, salt);
                float ax = (hA & 1023) * (1f / 1023f);
                float gate = smoothstep(ax, ax + 0.12f, presence);
                if (gate <= 0f) {
                    continue;
                }
                int hE = hash3(kx, 2, kz, salt);
                float life = (hE & 1023) * (1f / 1023f);
                gate *= smoothstep(0f, 0.2f, life) * (1f - smoothstep(0.8f, 1.0f, life));
                if (gate <= 0f) {
                    continue;
                }
                float ay = ((hA >>> 10) & 1023) * (1f / 1023f);
                float r = (minR + (maxR - minR) * (ay * ay)) * gate;
                if (r < 6f) {
                    continue;
                }

                int hB = hash3(kx, 1, kz, salt);
                float bx = (hB & 1023) * (1f / 1023f);
                float by = ((hB >>> 10) & 1023) * (1f / 1023f);
                float bz = ((hB >>> 20) & 1023) * (1f / 1023f);
                float dx = px - (idx + 0.15f + 0.7f * bx) * cell;
                float dz = pz - (idz + 0.15f + 0.7f * by) * cell;

                float az = ((hA >>> 20) & 1023) * (1f / 1023f);
                float h = (minH + (maxH - minH) * (float) Math.sqrt(az)) * (0.35f + 0.65f * gate);
                float base = bz * maxBase;

                float ey = ((hE >>> 10) & 1023) * (1f / 1023f);
                float ez = ((hE >>> 20) & 1023) * (1f / 1023f);
                int angleIdx = (int) (ey * 1024f) & 1023;
                float ca = COS_LUT[angleIdx];
                float sa = SIN_LUT[angleIdx];
                float along = (ca * dx + sa * dz) * (1f + ez * 0.4f);
                float across = -sa * dx + ca * dz;
                float rel = (float) Math.sqrt(along * along + across * across) / r;
                if (rel < 1.9f) {
                    addDome(rel, r, h, base);
                }

                for (int j = 0; j < shoulders; j++) {
                    int hF = hash3(kx, 3 + j, kz, salt);
                    float fx = (hF & 1023) * (1f / 1023f);
                    float fy = ((hF >>> 10) & 1023) * (1f / 1023f);
                    float fz = ((hF >>> 20) & 1023) * (1f / 1023f);
                    int turnIdx = (int) (fx * 1024f) & 1023;
                    float sr = r * (0.32f + 0.30f * fy);
                    float offX = COS_LUT[turnIdx] * r * (0.5f + 0.45f * fz);
                    float offZ = SIN_LUT[turnIdx] * r * (0.5f + 0.45f * fz);
                    float ddx = dx - offX;
                    float ddz = dz - offZ;
                    float sRel = (float) Math.sqrt(ddx * ddx + ddz * ddz) / sr;
                    if (sRel < 1.9f) {
                        addDome(sRel, sr, h * (0.4f + 0.5f * fy), base);
                    }
                }
            }
        }
    }

    private void addDome(float rel, float radius, float height, float base) {
        int slot = domeCount;
        if (domeCount == MAX_DOMES) {
            slot = -1;
            float worst = rel;
            for (int i = 0; i < MAX_DOMES; i++) {
                if (domeR[i] > worst) {
                    worst = domeR[i];
                    slot = i;
                }
            }
            if (slot < 0) {
                return;
            }
        } else {
            domeCount++;
        }
        domeR[slot] = rel;
        domeSize[slot] = Math.min(radius, height);
        domeHeight[slot] = height;
        domeBase[slot] = base;
        float ratio = clamp01((height / Math.max(radius, 1e-4f) - 0.8f) / 1.2f);
        float st = ratio * ratio * (3f - 2f * ratio);
        domeShape[slot] = 2.0f + 1.2f * st;
    }

    /**
     * Exact port of cloud_shape.glsl density(vec3 p) using superellipse SDF +
     * 4-octave inverted 3D Worley erosion (128, 64, 32, 16) with fast envelope bounds.
     */
    private float evalColumnDensity(float x, float y, float z, float thickness) {
        boolean reachable = deckTop > 0f && y < deckTop + 20f;
        float maxS = -1e3f;
        float minS = -1e3f;
        float topCap = (thickness - y) * 0.8f - 2.0f;
        if (topCap <= 0f) {
            return 0f;
        }
        for (int i = 0; i < domeCount; i++) {
            float h = Math.abs(y - domeBase[i]) / Math.max(domeHeight[i], 1e-4f);
            float amp = domeAmp[i];
            if (domeR[i] > 1.75f || h > 1.75f) {
                colEnv[i] = -amp * 1.5f;
                colAmp[i] = amp;
                continue;
            }
            float e = domeShape[i];
            float hPow = (e == 2.0f) ? (h * h) : fastPow(h, e);
            float sum = Math.max(1e-8f, domeRPow[i] + hPow);
            float dist = (e == 2.0f) ? (float) Math.sqrt(sum) : fastPow(sum, domeInvShape[i]);
            float env = (1.0f - dist) * domeSize[i];
            colEnv[i] = env;
            colAmp[i] = amp;
            if (env + amp * 1.1f > 0f && y > domeBase[i] - 8f) {
                reachable = true;
            }
            float botBase = (y - domeBase[i]) * 1.5f + 2.0f;
            float hi = Math.min(env + amp * 1.21f, botBase + 1.21f * 9.0f);
            float lo = Math.min(env - amp * 1.65f, botBase - 1.65f * 9.0f);
            if (hi > maxS) maxS = hi;
            if (lo > minS) minS = lo;
        }
        if (!reachable) {
            return 0f;
        }
        if (deckTop > 0f) {
            float deckBot = (y - deckBase) * 1.5f + 2.0f;
            float dHi = Math.min(deckTop - y + 18f * 1.21f, deckBot + 1.21f * 10f);
            float dLo = Math.min(deckTop - y - 18f * 1.65f, deckBot - 1.65f * 10f);
            if (dHi > maxS) maxS = dHi;
            if (dLo > minS) minS = dLo;
        }
        if (Math.min(maxS, topCap) <= 0f) {
            return 0f;
        }
        if (Math.min(minS, topCap) >= 20f) {
            return 1.0f;
        }

        float a128 = 1.0f - worley3Cached(0, x / 128f, y / 128f, z / 128f, 512, 60);
        float a64 = 1.0f - worley3Cached(1, x / 64f, y / 64f, z / 64f, 1024, 61);
        // Tight bounds using a32, a16 in [-0.74, 1.0]: coarse remainder in [-0.163, +0.220], fine in [-0.555, +0.750].
        float coarseBase = a128 * 0.38f + a64 * 0.40f - 0.45f;
        float fineBase = a64 * 0.25f - 0.45f;
        float coarseHi = (coarseBase + 0.220f) * 2.2f;
        float coarseLo = (coarseBase - 0.163f) * 2.2f;
        float fineHi = (fineBase + 0.750f) * 2.2f;
        float fineLo = (fineBase - 0.555f) * 2.2f;
        float estHi = -1e3f;
        float estLo = -1e3f;
        for (int i = 0; i < domeCount; i++) {
            float wMix = domeWMix[i];
            float pHi = fineHi + (coarseHi - fineHi) * wMix;
            float pLo = fineLo + (coarseLo - fineLo) * wMix;
            float b = (y - domeBase[i]) * 1.5f + 2.0f;
            float tHi = Math.min(colEnv[i] + colAmp[i] * pHi, b + pHi * 9.0f);
            float tLo = Math.min(colEnv[i] + colAmp[i] * pLo, b + pLo * 9.0f);
            if (tHi > estHi) estHi = tHi;
            if (tLo > estLo) estLo = tLo;
        }
        if (deckTop > 0f) {
            float db = (y - deckBase) * 1.5f + 2.0f;
            float dHi = Math.min(deckTop - y + 18f * coarseHi, db + coarseHi * 10.0f);
            float dLo = Math.min(deckTop - y + 18f * coarseLo, db + coarseLo * 10.0f);
            if (dHi > estHi) estHi = dHi;
            if (dLo > estLo) estLo = dLo;
        }
        if (Math.min(estHi, topCap) <= 0f) {
            return 0f;
        }
        if (Math.min(estLo, topCap) >= 20f) {
            return 1.0f;
        }

        float a32 = 1.0f - worley3Cached(2, x / 32f, y / 32f, z / 32f, 2048, 62);
        float a16 = 1.0f - worley3Cached(3, x / 16f, y / 16f, z / 16f, 4096, 63);
        float coarse = (coarseBase + a32 * 0.20f + a16 * 0.02f) * 2.2f;
        float fine = (fineBase + a32 * 0.62f + a16 * 0.13f) * 2.2f;

        float s = -1e3f;
        for (int i = 0; i < domeCount; i++) {
            float puff = fine + (coarse - fine) * domeWMix[i];
            float dTerm = Math.min(colEnv[i] + colAmp[i] * puff,
                    (y - domeBase[i]) * 1.5f + 2.0f + puff * 9.0f);
            if (dTerm > s) {
                s = dTerm;
            }
        }
        if (deckTop > 0f) {
            float deckTerm = Math.min(deckTop - y + 18f * coarse,
                    (y - deckBase) * 1.5f + 2.0f + coarse * 10.0f);
            if (deckTerm > s) {
                s = deckTerm;
            }
        }
        s = Math.min(s, topCap);
        return s <= 0f ? 0f : 0.12f + 0.88f * clamp01(s / 20.0f);
    }

    /** Exact port of noise.glsl hashU (32-bit unsigned mix). */
    private static int hashU(int x) {
        x ^= x >>> 16;
        x *= 0x7feb352d;
        x ^= x >>> 15;
        x *= 0x846ca68b;
        x ^= x >>> 16;
        return x;
    }

    private int hash3(int cx, int cy, int cz, int salt) {
        return hashU(cx ^ hashU(cy ^ hashU(cz ^ hashU(salt ^ volumeSeed))));
    }

    /** Exact port of common.glsl hash01 for voxel light micro-tone variation. */
    private static float hash01(int cx, int cy, int cz) {
        int h = cx * 73856093 ^ cy * 19349663 ^ cz * 83492791;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        h ^= h >>> 15;
        return (h & 65535) / 65535.0f;
    }

    private static int floorDiv(int a, int b) {
        return Math.floorDiv(a, b);
    }

    private float gradDot2(int gx, int gz, int mask, int salt, float dx, float dz) {
        int h = hash3(gx & mask, 0, gz & mask, salt);
        int idx = (h >>> 6) & 1023;
        return COS_LUT[idx] * dx + SIN_LUT[idx] * dz;
    }

    private float noise2(float px, float pz, int period, int salt) {
        int cx = floor(px);
        int cz = floor(pz);
        float fx = px - cx;
        float fz = pz - cz;
        float ux = fx * fx * fx * (fx * (fx * 6f - 15f) + 10f);
        float uz = fz * fz * fz * (fz * (fz * 6f - 15f) + 10f);
        int mask = period - 1;
        float n00 = gradDot2(cx, cz, mask, salt, fx, fz);
        float n10 = gradDot2(cx + 1, cz, mask, salt, fx - 1f, fz);
        float n01 = gradDot2(cx, cz + 1, mask, salt, fx, fz - 1f);
        float n11 = gradDot2(cx + 1, cz + 1, mask, salt, fx - 1f, fz - 1f);
        float mx0 = n00 + (n10 - n00) * ux;
        float mx1 = n01 + (n11 - n01) * ux;
        return mx0 + (mx1 - mx0) * uz;
    }

    private float fbm2(float px, float pz, int period, int octaves, int salt) {
        float sum = 0f;
        float amp = 1f;
        float norm = 0f;
        for (int i = 0; i < octaves; i++) {
            sum += amp * noise2(px, pz, period, salt + i * 101);
            norm += amp;
            px *= 2f;
            pz *= 2f;
            period *= 2;
            amp *= 0.5f;
        }
        return (sum / norm) * 1.45f;
    }

    private float worley3Cached(int slot, float px, float py, float pz, int period, int salt) {
        int cx = floor(px);
        int cy = floor(py);
        int cz = floor(pz);
        float fx = px - cx;
        float fy = py - cy;
        float fz = pz - cz;
        int base = slot * 27;
        if (worleyLastCx[slot] != cx || worleyLastCy[slot] != cy || worleyLastCz[slot] != cz
                || worleyLastSeed[slot] != volumeSeed) {
            worleyLastCx[slot] = cx;
            worleyLastCy[slot] = cy;
            worleyLastCz[slot] = cz;
            worleyLastSeed[slot] = volumeSeed;
            int mask = period - 1;
            int idx = base;
            for (int oz = -1; oz <= 1; oz++) {
                int kz = (cz + oz) & mask;
                for (int oy = -1; oy <= 1; oy++) {
                    int ky = (cy + oy) & mask;
                    for (int ox = -1; ox <= 1; ox++) {
                        int h = hash3((cx + ox) & mask, ky, kz, salt);
                        worleyPtsX[idx] = ox + (h & 1023) * (1f / 1023f);
                        worleyPtsY[idx] = oy + ((h >>> 10) & 1023) * (1f / 1023f);
                        worleyPtsZ[idx] = oz + ((h >>> 20) & 1023) * (1f / 1023f);
                        idx++;
                    }
                }
            }
        }
        float best = 8.0f;
        for (int i = base, end = base + 27; i < end; i++) {
            float dx = worleyPtsX[i] - fx;
            float dy = worleyPtsY[i] - fy;
            float dz = worleyPtsZ[i] - fz;
            float d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < best) {
                best = d2;
            }
        }
        return (float) Math.sqrt(best);
    }

    /** Fast <0.3%-error pow(x, p) for positive x using float exponent+mantissa approximation. */
    private static float fastPow(float x, float p) {
        if (x <= 1e-6f) {
            return 0f;
        }
        int xi = Float.floatToRawIntBits(x);
        float m = Float.intBitsToFloat((xi & 0x007FFFFF) | 0x3F800000);
        float log2 = (xi >> 23) - 127.0f + (m - 1.0f) * (1.442695f - 0.442695f * (m - 1.0f));
        float y = log2 * p;
        int yi = floor(y);
        float yf = y - yi;
        float exp2Frac = 1.0f + yf * (0.693147f + 0.306853f * yf);
        int expBits = yi + 127;
        if (expBits <= 0) {
            return 0f;
        }
        if (expBits >= 255) {
            return Float.MAX_VALUE;
        }
        return Float.intBitsToFloat((expBits << 23)) * exp2Frac;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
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
