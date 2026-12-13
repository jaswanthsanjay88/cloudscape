package com.cloudscape.common;

import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns the cloud field: which regions exist, how the pattern drifts with the
 * wind, and which regions need remeshing. Loader-agnostic.
 *
 * Drift model: the mesher samples pattern space (world cell + integer wind
 * offset); the finished mesh is then translated each frame by the fractional
 * remainder, so drift is perfectly smooth while remeshing only happens when
 * the integer offset steps — a few times a minute at default wind speed.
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
    private final ExecutorService mesherExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "Cloudscape-Mesher");
        thread.setDaemon(true);
        return thread;
    });

    private long seed = 0x5CA1E5L;
    private long revision;
    private float windBlocksX, windBlocksZ;
    private int offCellX, offCellZ;

    public CloudEngine(MeshFactory factory) {
        this(factory, false);
    }

    public CloudEngine(MeshFactory factory, boolean volumetric) {
        this.factory = factory;
        this.volumetric = volumetric;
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

    /** Advances the wind by a block delta since the previous frame. */
    public void update(float deltaBlocksX, float deltaBlocksZ) {
        windBlocksX += deltaBlocksX;
        windBlocksZ += deltaBlocksZ;
        int cx = (int) Math.floor(windBlocksX / settings.cellSizeXZ);
        int cz = (int) Math.floor(windBlocksZ / settings.cellSizeXZ);
        if (cx != offCellX || cz != offCellZ) {
            offCellX = cx;
            offCellZ = cz;
            markAllDirty();
        }
    }

    public float shiftX() {
        return windBlocksX - offCellX * settings.cellSizeXZ;
    }

    public float shiftZ() {
        return windBlocksZ - offCellZ * settings.cellSizeXZ;
    }

    public int regionCells() {
        return volumetric ? CloudMesher.VOLUME_REGION_CELLS : CloudMesher.REGION_CELLS;
    }

    public int camRegionX(float camX) {
        return Math.floorDiv((int) Math.floor(camX / settings.cellSizeXZ) - offCellX, regionCells());
    }

    public int camRegionZ(float camZ) {
        return Math.floorDiv((int) Math.floor(camZ / settings.cellSizeXZ) - offCellZ, regionCells());
    }

    /** World position of a region's min corner. */
    public float regionWorldX(int rx) {
        return (rx * (float) regionCells() + offCellX) * settings.cellSizeXZ + shiftX();
    }

    public float regionWorldZ(int rz) {
        return (rz * (float) regionCells() + offCellZ) * settings.cellSizeXZ + shiftZ();
    }

    public void clear() {
        for (Entry e : regions.values()) {
            e.mesh.close();
        }
        regions.clear();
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
        for (int dz = -radiusRegions; dz <= radiusRegions; dz++) {
            for (int dx = -radiusRegions; dx <= radiusRegions; dx++) {
                int rx = camRX + dx, rz = camRZ + dz;
                long k = key(rx, rz);
                if (!regions.containsKey(k)) {
                    regions.put(k, new Entry(rx, rz, factory.create()));
                }
            }
        }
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
        int rebuilt = 0;
        BuildResult result;
        while ((result = completedBuilds.poll()) != null) {
            Entry entry = result.entry;
            entry.pending = false;
            boolean current = regions.get(key(entry.rx, entry.rz)) == entry
                    && result.seed == seed
                    && result.revision == revision
                    && result.offX == offCellX
                    && result.offZ == offCellZ;
            if (!current) {
                continue;
            }
            if (result.failure != null) {
                throw new IllegalStateException("Cloud region meshing failed for " + entry.rx + "," + entry.rz,
                        result.failure);
            }
            entry.mesh.upload(result.quads, result.quads.length / FLOATS_PER_QUAD);
            entry.builtOffX = result.offX;
            entry.builtOffZ = result.offZ;
            entry.dirty = false;
            rebuilt++;
        }

        int scheduled = 0;
        for (Entry entry : regions.values()) {
            if (rebuilt + scheduled >= budget) {
                break;
            }
            if (!entry.pending && (entry.dirty || entry.builtOffX != offCellX || entry.builtOffZ != offCellZ)) {
                entry.pending = true;
                int offX = offCellX;
                int offZ = offCellZ;
                long buildSeed = seed;
                long buildRevision = revision;
                CloudSettings buildSettings = copyVolumeSettings();
                mesherExecutor.execute(() -> {
                    try {
                        CloudMesher workerMesher = new CloudMesher();
                        workerMesher.setSeed(buildSeed);
                        float[] quads = workerMesher.buildVolumeRegion(
                                entry.rx, entry.rz, offX, offZ, buildSettings);
                        completedBuilds.add(new BuildResult(
                                entry, offX, offZ, buildSeed, buildRevision, quads, null));
                    } catch (RuntimeException e) {
                        completedBuilds.add(new BuildResult(
                                entry, offX, offZ, buildSeed, buildRevision, null, e));
                    }
                });
                scheduled++;
            }
        }
        return rebuilt;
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
                ? mesher.buildVolumeRegion(e.rx, e.rz, offCellX, offCellZ, settings)
                : mesher.buildRegion(e.rx, e.rz, offCellX, offCellZ, settings);
        e.mesh.upload(quads, quads.length / FLOATS_PER_QUAD);
        e.builtOffX = offCellX;
        e.builtOffZ = offCellZ;
        e.dirty = false;
    }

    public Iterable<Entry> regions() {
        return regions.values();
    }

    public static final class Entry {
        public final int rx, rz;
        public final Mesh mesh;
        int builtOffX = Integer.MIN_VALUE, builtOffZ = Integer.MIN_VALUE;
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
        final int offX;
        final int offZ;
        final long seed;
        final long revision;
        final float[] quads;
        final RuntimeException failure;

        BuildResult(Entry entry, int offX, int offZ, long seed, long revision,
                    float[] quads, RuntimeException failure) {
            this.entry = entry;
            this.offX = offX;
            this.offZ = offZ;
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
