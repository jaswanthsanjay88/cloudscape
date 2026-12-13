package com.cloudscape.common;

/**
 * Deterministic two-octave value noise in [0, 1], seeded from the world seed.
 * Pure integer hashing so the field is identical on every machine.
 */
public final class Noise2D {
    private long seed;

    public Noise2D(long seed) {
        this.seed = seed;
    }

    public void setSeed(long seed) {
        this.seed = seed;
    }

    private static long hash(long x, long z, long seed) {
        long h = x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL ^ seed;
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= (h >>> 33);
        return h;
    }

    private static float rand(long x, long z, long salt) {
        return ((hash(x, z, salt) >>> 40) & 0xFFFFFF) / (float) (1 << 24);
    }

    private static float fade(float t) {
        return t * t * (3f - 2f * t);
    }

    private static int floor(float v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }

    private float octave(float x, float z, long salt) {
        int x0 = floor(x), z0 = floor(z);
        float fx = fade(x - x0), fz = fade(z - z0);
        float a = rand(x0, z0, seed + salt);
        float b = rand(x0 + 1, z0, seed + salt);
        float c = rand(x0, z0 + 1, seed + salt);
        float d = rand(x0 + 1, z0 + 1, seed + salt);
        return a + (b - a) * fx + (c - a) * fz + (a - b - c + d) * fx * fz;
    }

    /** Two octaves: broad continent shapes plus fine raggedness. */
    public float sample(float x, float z) {
        float n1 = octave(x * 0.055f, z * 0.055f, 0x1F123BB5L);
        float n2 = octave(x * 0.150f, z * 0.150f, 0x27D4EB2FL);
        float v = n1 * 0.68f + n2 * 0.32f;
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }
}
