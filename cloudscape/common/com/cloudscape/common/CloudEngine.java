package com.cloudscape.common;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the cloud field: which regions exist, how the pattern drifts with the
 * wind, and which regions need remeshing. Loader-agnostic.
 *
 * For the volumetric 26.x path, regions live in cloud-pattern space and are
 * translated smoothly by windBlocksX/Z without ever triggering mass remeshing
 * on wind drift. Distant tiles automatically use coarser LOD voxel sizes and
 * all volumetric meshing runs off the render thread on a daemon worker pool.
 */
public final class CloudEngine {

    /** A GPU-side mesh for one region, owned by the loader. */
    public interface Mesh {
        void upload(float[] quads, int quadCount);

        int quadCount();

        void close();
    }

    public interface MeshFactory {
        Mesh create();
    }

    /** 13 floats per quad for legacy 2D columns: 4 corners (x,y,z) + shade. */
    public static final int FLOATS_PER_QUAD = 13;
    /** 18 floats per quad for volumetric clouds: 4 corners (x,y,z) + faceDir + opacity + 4 vertex lights. */
    public static final int VOLUME_FLOATS_PER_QUAD = 18;

    /** Dot-product threshold (~6 degrees) before triggering lazy off-thread sun relighting. */
    private static final float SUN_RELIGHT_DOT_THRESHOLD = 0.9945f;

    public final CloudSettings settings = new CloudSettings();

    private final MeshFactory factory;
    private final CloudMesher mesher = new CloudMesher();
    private final boolean volumetric;
    private final Map<Long, Entry> regions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<BuildResult> completedBuilds = new ConcurrentLinkedQueue<>();
    private final ThreadLocal<CloudMesher> workerMeshers = ThreadLocal.withInitial(CloudMesher::new);
    private final ExecutorService mesherExecutor;

    private long seed = 1234L;
    private long revision;
    private float windBlocksX, windBlocksZ;
    private int offCellX, offCellZ;
    private int lastCamRX, lastCamRZ;
    private int inFlightBuilds;
    private float sunX = 0.3489f, sunY = 0.8473f, sunZ = 0.3987f;
    private float lastRelightSunX = 0.3489f, lastRelightSunY = 0.8473f, lastRelightSunZ = 0.3987f;
    private boolean hasSunVector;

    public CloudEngine(MeshFactory factory) {
        this(factory, false);
    }

    public CloudEngine(MeshFactory factory, boolean volumetric) {
        this.factory = factory;
        this.volumetric = volumetric;
        if (volumetric) {
            int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
            AtomicInteger id = new AtomicInteger(1);
            this.mesherExecutor = Executors.newFixedThreadPool(threads, r -> {
                Thread thread = new Thread(r, "PixlSky-Mesher-" + id.getAndIncrement());
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });
        } else {
            this.mesherExecutor = null;
        }
    }

    public void setSeed(long seed) {
        if (seed != this.seed) {
            this.seed = seed;
            mesher.setSeed(seed);
            markAllDirty();
        }
    }

    public void markAllDirty() {
        revision++;
        for (Entry e : regions.values()) {
            e.dirty = true;
        }
    }

    /**
     * Updates the lighting vector from the active sun (or moon at night) and
     * marks existing volumetric tiles dirty for lazy off-thread relighting only
     * when the sun has moved noticeably (~6 degrees).
     */
    public void updateSunDirection(float sx, float sy, float sz) {
        if (!volumetric) {
            return;
        }
        // Keep grazing light above the horizon; near zenith match reference noon sun (0.35, 0.85, 0.40).
        float lx = sy < -0.05f ? -sx : sx;
        float ly = sy < -0.05f ? Math.max(0.18f, -sy) : Math.max(0.08f, sy);
        float lz = sy < -0.05f ? -sz : sz;
        if (ly > 0.55f) {
            float t = Math.min(1f, (ly - 0.55f) / 0.43f);
            float noonMix = t * t * (3f - 2f * t);
            lx = lx + (0.35f - lx) * noonMix;
            ly = ly + (0.85f - ly) * noonMix;
            lz = lz + (0.40f - lz) * noonMix;
        }
        float len = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (len < 1e-4f) {
            lx = 0.35f;
            ly = 0.85f;
            lz = 0.40f;
            len = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
        }
        sunX = lx / len;
        sunY = ly / len;
        sunZ = lz / len;

        if (!hasSunVector) {
            lastRelightSunX = sunX;
            lastRelightSunY = sunY;
            lastRelightSunZ = sunZ;
            hasSunVector = true;
            return;
        }
        float dot = sunX * lastRelightSunX + sunY * lastRelightSunY + sunZ * lastRelightSunZ;
        if (dot < SUN_RELIGHT_DOT_THRESHOLD) {
            lastRelightSunX = sunX;
            lastRelightSunY = sunY;
            lastRelightSunZ = sunZ;
            // Relight lazily off-thread without dropping existing meshes (no flash/pop).
            for (Entry e : regions.values()) {
                e.dirty = true;
            }
        }
    }

    /** Copies active config into the engine and remeshes if geometry parameters changed. */
    public void syncSettings(CloudSettings source) {
        if (source == null) {
            return;
        }
        boolean meshChanged = settings.baseY != source.baseY
                || settings.cellSizeXZ != source.cellSizeXZ
                || settings.cellSizeY != source.cellSizeY
                || settings.layers != source.layers
                || settings.density != source.density
                || settings.cloudQuality != source.cloudQuality;
        settings.enabled = source.enabled;
        settings.baseY = source.baseY;
        settings.cellSizeXZ = source.cellSizeXZ;
        settings.cellSizeY = source.cellSizeY;
        settings.layers = source.layers;
        settings.density = source.density;
        settings.cloudQuality = source.cloudQuality;
        settings.cloudDistance = source.cloudDistance;
        settings.windSpeed = source.windSpeed;
        settings.alpha = source.alpha;
        settings.rainDarkening = source.rainDarkening;
        settings.nightBrightness = source.nightBrightness;
        settings.respectOptiFine = source.respectOptiFine;
        settings.forceVanillaCloudsOff = source.forceVanillaCloudsOff;
        settings.shaderSupport = source.shaderSupport;
        settings.yieldToShaderClouds = source.yieldToShaderClouds;
        settings.yieldToVolumetricShaderClouds = source.yieldToVolumetricShaderClouds;
        settings.disableShaderPackClouds = source.disableShaderPackClouds;
        if (meshChanged) {
            markAllDirty();
        }
    }

    /** Advances the wind by a block delta since the previous frame. */
    public void update(float deltaBlocksX, float deltaBlocksZ) {
        windBlocksX += deltaBlocksX;
        windBlocksZ += deltaBlocksZ;
        if (volumetric) {
            // Volumetric tiles are anchored in cloud-pattern space, so wind drift
            // is a pure translation with zero remeshing overhead.
            return;
        }
        int cx = (int) Math.floor(windBlocksX / settings.cellSizeXZ);
        int cz = (int) Math.floor(windBlocksZ / settings.cellSizeXZ);
        if (cx != offCellX || cz != offCellZ) {
            offCellX = cx;
            offCellZ = cz;
            markAllDirty();
        }
    }

    public float shiftX() {
        return volumetric ? windBlocksX : windBlocksX - offCellX * settings.cellSizeXZ;
    }

    public float shiftZ() {
        return volumetric ? windBlocksZ : windBlocksZ - offCellZ * settings.cellSizeXZ;
    }

    public int regionCells() {
        return volumetric ? CloudMesher.VOLUME_REGION_CELLS : CloudMesher.REGION_CELLS;
    }

    public float regionWorldSize() {
        return regionCells() * (float) Math.max(1, settings.cellSizeXZ);
    }

    public int camRegionX(float camX) {
        int cs = Math.max(1, settings.cellSizeXZ);
        if (volumetric) {
            return Math.floorDiv((int) Math.floor((camX - windBlocksX) / cs), regionCells());
        }
        return Math.floorDiv((int) Math.floor(camX / cs) - offCellX, regionCells());
    }

    public int camRegionZ(float camZ) {
        int cs = Math.max(1, settings.cellSizeXZ);
        if (volumetric) {
            return Math.floorDiv((int) Math.floor((camZ - windBlocksZ) / cs), regionCells());
        }
        return Math.floorDiv((int) Math.floor(camZ / cs) - offCellZ, regionCells());
    }

    /** World position of a region's min corner. */
    public float regionWorldX(int rx) {
        if (volumetric) {
            return rx * (float) regionCells() * settings.cellSizeXZ + windBlocksX;
        }
        return (rx * (float) regionCells() + offCellX) * settings.cellSizeXZ + shiftX();
    }

    public float regionWorldZ(int rz) {
        if (volumetric) {
            return rz * (float) regionCells() * settings.cellSizeXZ + windBlocksZ;
        }
        return (rz * (float) regionCells() + offCellZ) * settings.cellSizeXZ + shiftZ();
    }

    public void clear() {
        revision++;
        for (Entry e : regions.values()) {
            e.mesh.close();
        }
        regions.clear();
        completedBuilds.clear();
        inFlightBuilds = 0;
    }

    public void gc(int camRX, int camRZ, int radiusRegions) {
        regions.values().removeIf(e -> {
            if (Math.abs(e.rx - camRX) > radiusRegions || Math.abs(e.rz - camRZ) > radiusRegions) {
                e.mesh.close();
                return true;
            }
            return false;
        });
    }

    public void ensure(int camRX, int camRZ, int radiusRegions) {
        lastCamRX = camRX;
        lastCamRZ = camRZ;
        for (int dz = -radiusRegions; dz <= radiusRegions; dz++) {
            for (int dx = -radiusRegions; dx <= radiusRegions; dx++) {
                int rx = camRX + dx, rz = camRZ + dz;
                long k = key(rx, rz);
                Entry entry = regions.get(k);
                if (entry == null) {
                    entry = new Entry(rx, rz, factory.create());
                    regions.put(k, entry);
                }
                if (volumetric) {
                    int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                    int desired = desiredLod(cheb, entry.builtLod, settings.cloudQuality);
                    if (entry.targetLod != desired) {
                        entry.targetLod = desired;
                        if (entry.builtLod != desired) {
                            entry.dirty = true;
                        }
                    }
                }
            }
        }
    }

    /**
     * Selects 4-block cells (step 1) within ~600 blocks (chebDist <= 4) and
     * 8-block cells (step 2) beyond 600 blocks with 1-tile hysteresis for 130+ FPS.
     */
    public static int desiredLod(int chebDist, int currentLod) {
        return desiredLod(chebDist, currentLod, 1);
    }

    public static int desiredLod(int chebDist, int currentLod, int cloudQuality) {
        // First build uses fast 4-block/8-block LOD so surrounding tiles appear immediately,
        // then chebDist <= 1 upgrades seamlessly in the background to 2-block high detail.
        if (currentLod < 0) {
            return chebDist <= 5 ? 1 : 2;
        }
        if (cloudQuality >= 2) {
            if (currentLod == 0) {
                return chebDist <= 2 ? 0 : (chebDist <= 5 ? 1 : 2);
            }
            if (chebDist <= 1) {
                return 0;
            }
        }
        if (currentLod == 1) {
            return chebDist <= 5 ? 1 : 2;
        }
        if (currentLod == 2) {
            return chebDist <= 3 ? 1 : 2;
        }
        return chebDist <= 4 ? 1 : 2;
    }

    /** Rebuilds up to {@code budget} stale regions per call to spread the cost across frames. */
    public int rebuildSome(int budget) {
        if (volumetric) {
            return rebuildVolumeSome(budget);
        }
        int rebuilt = 0;
        for (Entry e : regions.values()) {
            if (rebuilt >= budget) {
                break;
            }
            if (e.dirty || e.builtOffX != offCellX || e.builtOffZ != offCellZ) {
                rebuild(e);
                rebuilt++;
            }
        }
        return rebuilt;
    }

    private int rebuildVolumeSome(int budget) {
        int uploaded = 0;
        int uploadCap = Math.max(8, budget * 3);
        BuildResult result;
        while (uploaded < uploadCap && (result = completedBuilds.poll()) != null) {
            inFlightBuilds = Math.max(0, inFlightBuilds - 1);
            Entry entry = result.entry;
            entry.pending = false;
            boolean current = regions.get(key(entry.rx, entry.rz)) == entry
                    && result.seed == seed
                    && result.revision == revision;
            if (!current) {
                continue;
            }
            if (result.failure != null) {
                throw new IllegalStateException("Cloud region meshing failed for " + entry.rx + "," + entry.rz,
                        result.failure);
            }
            entry.mesh.upload(result.quads, result.quads.length / VOLUME_FLOATS_PER_QUAD);
            entry.builtOffX = 0;
            entry.builtOffZ = 0;
            entry.builtLod = result.lodStep;
            entry.builtSunX = result.sunX;
            entry.builtSunY = result.sunY;
            entry.builtSunZ = result.sunZ;
            float sunDot = entry.builtSunX * sunX + entry.builtSunY * sunY + entry.builtSunZ * sunZ;
            entry.dirty = (entry.targetLod != result.lodStep) || (sunDot < SUN_RELIGHT_DOT_THRESHOLD);
            uploaded++;
        }

        int maxInFlight = Math.max(16, budget * 6);
        if (inFlightBuilds >= maxInFlight) {
            return uploaded;
        }

        // Collect stale entries and prioritize nearest tiles first so nearby clouds appear first.
        List<Entry> stale = null;
        for (Entry entry : regions.values()) {
            if (!entry.pending && (entry.dirty || entry.builtLod != entry.targetLod)) {
                if (stale == null) {
                    stale = new ArrayList<>();
                }
                stale.add(entry);
            }
        }
        if (stale == null) {
            return uploaded;
        }
        final int crx = lastCamRX;
        final int crz = lastCamRZ;
        stale.sort(Comparator.comparingInt(e -> {
            int dx = e.rx - crx;
            int dz = e.rz - crz;
            return dx * dx + dz * dz;
        }));

        int scheduled = 0;
        int scheduleCap = Math.max(8, budget * 2);
        for (Entry entry : stale) {
            if (scheduled >= scheduleCap || inFlightBuilds >= maxInFlight) {
                break;
            }
            entry.pending = true;
            inFlightBuilds++;
            int lodStep = entry.targetLod;
            long buildSeed = seed;
            long buildRevision = revision;
            float sx = sunX;
            float sy = sunY;
            float sz = sunZ;
            CloudSettings buildSettings = copyVolumeSettings();
            mesherExecutor.execute(() -> {
                try {
                    CloudMesher workerMesher = workerMeshers.get();
                    workerMesher.setSeed(buildSeed);
                    float[] quads = workerMesher.buildVolumeRegion(
                            entry.rx, entry.rz, 0, 0, buildSettings, lodStep, sx, sy, sz);
                    completedBuilds.add(new BuildResult(
                            entry, lodStep, buildSeed, buildRevision, sx, sy, sz, quads, null));
                } catch (RuntimeException e) {
                    completedBuilds.add(new BuildResult(
                            entry, lodStep, buildSeed, buildRevision, sx, sy, sz, null, e));
                }
            });
            scheduled++;
        }
        return uploaded;
    }

    private CloudSettings copyVolumeSettings() {
        CloudSettings copy = new CloudSettings();
        copy.baseY = settings.baseY;
        copy.cellSizeXZ = settings.cellSizeXZ;
        copy.cellSizeY = settings.cellSizeY;
        copy.layers = settings.layers;
        copy.density = settings.density;
        copy.cloudQuality = settings.cloudQuality;
        return copy;
    }

    private void rebuild(Entry e) {
        if (volumetric) {
            float[] quads = mesher.buildVolumeRegion(e.rx, e.rz, 0, 0, settings, e.targetLod, sunX, sunY, sunZ);
            e.mesh.upload(quads, quads.length / VOLUME_FLOATS_PER_QUAD);
            e.builtSunX = sunX;
            e.builtSunY = sunY;
            e.builtSunZ = sunZ;
        } else {
            float[] quads = mesher.buildRegion(e.rx, e.rz, offCellX, offCellZ, settings);
            e.mesh.upload(quads, quads.length / FLOATS_PER_QUAD);
        }
        e.builtOffX = offCellX;
        e.builtOffZ = offCellZ;
        e.builtLod = e.targetLod;
        e.dirty = false;
    }

    public Iterable<Entry> regions() {
        return regions.values();
    }

    public static final class Entry {
        public final int rx, rz;
        public final Mesh mesh;
        int builtOffX = Integer.MIN_VALUE, builtOffZ = Integer.MIN_VALUE;
        int builtLod = -1;
        int targetLod = 1;
        float builtSunX, builtSunY = 1f, builtSunZ;
        boolean dirty = true;
        volatile boolean pending;

        Entry(int rx, int rz, Mesh mesh) {
            this.rx = rx;
            this.rz = rz;
            this.mesh = mesh;
        }

        public int builtLod() {
            return builtLod;
        }
    }

    private static final class BuildResult {
        final Entry entry;
        final int lodStep;
        final long seed;
        final long revision;
        final float sunX, sunY, sunZ;
        final float[] quads;
        final RuntimeException failure;

        BuildResult(Entry entry, int lodStep, long seed, long revision,
                    float sunX, float sunY, float sunZ,
                    float[] quads, RuntimeException failure) {
            this.entry = entry;
            this.lodStep = lodStep;
            this.seed = seed;
            this.revision = revision;
            this.sunX = sunX;
            this.sunY = sunY;
            this.sunZ = sunZ;
            this.quads = quads;
            this.failure = failure;
        }
    }

    private static long key(int rx, int rz) {
        return ((long) rx << 32) ^ (rz & 0xFFFFFFFFL);
    }
}
