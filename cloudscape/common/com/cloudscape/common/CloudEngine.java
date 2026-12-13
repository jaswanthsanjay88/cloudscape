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

    /** 13 floats per quad: 4 corners (x,y,z) + shade. */
    public static final int FLOATS_PER_QUAD = 13;

    public final CloudSettings settings = new CloudSettings();

    private final MeshFactory factory;
    private final CloudMesher mesher = new CloudMesher();
    private final boolean volumetric;
    private final Map<Long, Entry> regions = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<BuildResult> completedBuilds = new ConcurrentLinkedQueue<>();
    private final ThreadLocal<CloudMesher> workerMeshers = ThreadLocal.withInitial(CloudMesher::new);
    private final ExecutorService mesherExecutor;

    private long seed = 0x5CA1E5L;
    private long revision;
    private float windBlocksX, windBlocksZ;
    private int offCellX, offCellZ;
    private int lastCamRX, lastCamRZ;
    private int inFlightBuilds;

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
                Thread thread = new Thread(r, "Cloudscape-Mesher-" + id.getAndIncrement());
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

    /** Copies active config into the engine and remeshes if geometry parameters changed. */
    public void syncSettings(CloudSettings source) {
        if (source == null) {
            return;
        }
        boolean meshChanged = settings.baseY != source.baseY
                || settings.cellSizeXZ != source.cellSizeXZ
                || settings.cellSizeY != source.cellSizeY
                || settings.layers != source.layers
                || settings.density != source.density;
        settings.enabled = source.enabled;
        settings.baseY = source.baseY;
        settings.cellSizeXZ = source.cellSizeXZ;
        settings.cellSizeY = source.cellSizeY;
        settings.layers = source.layers;
        settings.density = source.density;
        settings.cloudDistance = source.cloudDistance;
        settings.windSpeed = source.windSpeed;
        settings.alpha = source.alpha;
        settings.rainDarkening = source.rainDarkening;
        settings.nightBrightness = source.nightBrightness;
        settings.respectOptiFine = source.respectOptiFine;
        settings.forceVanillaCloudsOff = source.forceVanillaCloudsOff;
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
                    int desired = desiredLod(cheb, entry.builtLod);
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
     * Selects LOD voxel step (1 = 4-block near, 2 = 8-block mid, 4 = 16-block far)
     * with one-tile hysteresis so moving along a ring boundary does not thrash.
     */
    public static int desiredLod(int chebDist, int currentLod) {
        if (currentLod == 1) {
            if (chebDist <= 3) return 1;
            return chebDist <= 4 ? 2 : 4;
        }
        if (currentLod == 2) {
            if (chebDist <= 1) return 1;
            if (chebDist <= 5) return 2;
            return 4;
        }
        if (currentLod == 4) {
            if (chebDist <= 1) return 1;
            if (chebDist <= 3) return 2;
            return 4;
        }
        if (chebDist <= 2) return 1;
        if (chebDist <= 4) return 2;
        return 4;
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
        int uploadCap = Math.max(4, budget * 2);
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
            entry.mesh.upload(result.quads, result.quads.length / FLOATS_PER_QUAD);
            entry.builtOffX = 0;
            entry.builtOffZ = 0;
            entry.builtLod = result.lodStep;
            entry.dirty = (entry.targetLod != result.lodStep);
            uploaded++;
        }

        int maxInFlight = Math.max(8, budget * 4);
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
        int scheduleCap = Math.max(budget, 4);
        for (Entry entry : stale) {
            if (scheduled >= scheduleCap || inFlightBuilds >= maxInFlight) {
                break;
            }
            entry.pending = true;
            inFlightBuilds++;
            int lodStep = entry.targetLod;
            long buildSeed = seed;
            long buildRevision = revision;
            CloudSettings buildSettings = copyVolumeSettings();
            mesherExecutor.execute(() -> {
                try {
                    CloudMesher workerMesher = workerMeshers.get();
                    workerMesher.setSeed(buildSeed);
                    float[] quads = workerMesher.buildVolumeRegion(
                            entry.rx, entry.rz, 0, 0, buildSettings, lodStep);
                    completedBuilds.add(new BuildResult(
                            entry, lodStep, buildSeed, buildRevision, quads, null));
                } catch (RuntimeException e) {
                    completedBuilds.add(new BuildResult(
                            entry, lodStep, buildSeed, buildRevision, null, e));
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
        return copy;
    }

    private void rebuild(Entry e) {
        float[] quads = volumetric
                ? mesher.buildVolumeRegion(e.rx, e.rz, 0, 0, settings, e.targetLod)
                : mesher.buildRegion(e.rx, e.rz, offCellX, offCellZ, settings);
        e.mesh.upload(quads, quads.length / FLOATS_PER_QUAD);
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
        int builtLod;
        int targetLod = 1;
        boolean dirty = true;
        volatile boolean pending;

        Entry(int rx, int rz, Mesh mesh) {
            this.rx = rx;
            this.rz = rz;
            this.mesh = mesh;
        }
    }

    private static final class BuildResult {
        final Entry entry;
        final int lodStep;
        final long seed;
        final long revision;
        final float[] quads;
        final RuntimeException failure;

        BuildResult(Entry entry, int lodStep, long seed, long revision,
                    float[] quads, RuntimeException failure) {
            this.entry = entry;
            this.lodStep = lodStep;
            this.seed = seed;
            this.revision = revision;
            this.quads = quads;
            this.failure = failure;
        }
    }

    private static long key(int rx, int rz) {
        return ((long) rx << 32) ^ (rz & 0xFFFFFFFFL);
    }
}
