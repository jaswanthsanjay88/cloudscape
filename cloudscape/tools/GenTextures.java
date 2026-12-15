import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;

/**
 * Procedural texture generator for the PixlSky kit. Produces:
 *  - dist/curseforge-kit/logo.png          (512x512 project logo)
 *  - pixlsky icon + logo                   (mod jar icons)
 *  - dist/vanilla-resource-pack/...        (standalone vanilla cloud texture + pack.png)
 *
 * Everything is generated at runtime from seeded, tileable value noise.
 */
public final class GenTextures {

    // ---------- tileable value noise ----------

    private static int mod(int v, int m) {
        return ((v % m) + m) % m;
    }

    private static long hash(int x, int z, long salt) {
        long h = x * 0x9E3779B97F4A7C15L ^ z * 0xC2B2AE3D27D4EB4FL ^ salt;
        h ^= (h >>> 33);
        h *= 0xFF51AFD7ED558CCDL;
        h ^= (h >>> 33);
        h *= 0xC4CEB9FE1A85EC53L;
        h ^= (h >>> 33);
        return h;
    }

    private static float rand(int x, int z, long salt) {
        return ((hash(x, z, salt) >>> 40) & 0xFFFFFF) / (float) (1 << 24);
    }

    private static float fade(float t) {
        return t * t * (3f - 2f * t);
    }

    /** Periodic value noise so the texture tiles seamlessly. */
    private static float pnoise(float x, float z, int period, long salt) {
        int x0 = (int) Math.floor(x), z0 = (int) Math.floor(z);
        float fx = fade(x - x0), fz = fade(z - z0);
        int x1 = mod(x0 + 1, period), z1 = mod(z0 + 1, period);
        x0 = mod(x0, period);
        z0 = mod(z0, period);
        float a = rand(x0, z0, salt), b = rand(x1, z0, salt);
        float c = rand(x0, z1, salt), d = rand(x1, z1, salt);
        return a + (b - a) * fx + (c - a) * fz + (a - b - c + d) * fx * fz;
    }

    /** Three octaves of tileable noise, lattice periods 8/16/32. */
    private static float fbm(float u, float v) {
        float n1 = pnoise(u * 8f, v * 8f, 8, 0x51ED27L);
        float n2 = pnoise(u * 16f, v * 16f, 16, 0x9E3779BL);
        float n3 = pnoise(u * 32f, v * 32f, 32, 0x2545F49L);
        return n1 * 0.55f + n2 * 0.30f + n3 * 0.15f;
    }

    // ---------- vanilla cloud texture ----------

    private static void writeCloudTexture(File out, int size, int stepPx, float threshold) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        out.getParentFile().mkdirs();
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                // quantize into chunky steps for the blocky look, then feather edges slightly
                int bx = (x / stepPx) * stepPx, by = (y / stepPx) * stepPx;
                float v = fbm(bx / (float) size, by / (float) size);
                float a = (v - threshold) / 0.035f; // ~2px feather at the border
                a = Math.max(0f, Math.min(1f, a));
                int alpha = Math.round(a * 255f);
                int rgb = (alpha << 24) | 0x00FFFFFF;
                img.setRGB(x, y, rgb);
            }
        }
        ImageIO.write(img, "png", out);
    }

    // ---------- logo / icon ----------

    private static void writeLogo(File out, int size) throws IOException {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        float s = size;

        for (int y = 0; y < size; y++) {
            float t = y / s;
            // sky: deep blue up top, pale near the bottom
            int r = Math.round(46 + t * (168 - 46));
            int g = Math.round(110 + t * (205 - 110));
            int b = Math.round(198 + t * (240 - 198));
            for (int x = 0; x < size; x++) {
                img.setRGB(x, y, (255 << 24) | (r << 16) | (g << 8) | b);
            }
        }

        drawBlockyCloud(img, size * 0.52f, size * 0.46f, size * 0.30f);
        drawBlockyCloud(img, size * 0.22f, size * 0.66f, size * 0.16f);
        drawBlockyCloud(img, size * 0.80f, size * 0.70f, size * 0.13f);

        ImageIO.write(img, "png", out);
    }

    /** A little blocky cloud built from shaded squares. */
    private static void drawBlockyCloud(BufferedImage img, float cx, float baseY, float halfW) {
        int size = img.getWidth();
        float unit = halfW / 5f; // voxel size
        // heights per column: a blocky mound profile
        int[] cols = {2, 3, 4, 4, 3, 2, 1};
        int n = cols.length;
        float totalW = n * unit;
        for (int i = 0; i < n; i++) {
            float x0 = cx - totalW / 2f + i * unit;
            for (int j = 0; j < cols[i]; j++) {
                float y1 = baseY - j * unit;
                float y0 = y1 - unit;
                float shade;
                if (j == cols[i] - 1) {
                    shade = 1.00f;          // top
                } else if (i == n - 1) {
                    shade = 0.74f;          // side
                } else {
                    shade = 0.86f;          // front
                }
                int rgb = (255 << 24) | (Math.round(255 * shade) << 16)
                        | (Math.round(255 * shade) << 8) | Math.round(255 * shade);
                fillRectClipped(img, size, x0, y0, unit, unit, rgb);
            }
        }
    }

    private static void fillRectClipped(BufferedImage img, int size, float x0, float y0, float w, float h, int rgb) {
        int px0 = Math.max(0, Math.round(x0)), py0 = Math.max(0, Math.round(y0));
        int px1 = Math.min(size, Math.round(x0 + w)), py1 = Math.min(size, Math.round(y0 + h));
        for (int y = py0; y < py1; y++) {
            for (int x = px0; x < px1; x++) {
                img.setRGB(x, y, rgb);
            }
        }
    }

    private static void copy(File from, File to) throws IOException {
        java.nio.file.Files.createDirectories(to.getParentFile().toPath());
        java.nio.file.Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static void writeText(File f, String content) throws IOException {
        java.nio.file.Files.createDirectories(f.getParentFile().toPath());
        java.nio.file.Files.writeString(f.toPath(), content);
    }

    public static void main(String[] args) throws IOException {
        File root = new File(args.length > 0 ? args[0] : ".");

        File logo = new File(root, "logo-tmp.png");
        writeLogo(logo, 512);
        File icon = new File(root, "icon-tmp.png");
        writeLogo(icon, 128);

        // mod jar assets (both loaders)
        for (String loader : new String[]{"forge", "fabric", "fabric-26.3", "fabric-26.4"}) {
            copy(logo, new File(root, loader + "/src/main/resources/assets/pixlsky/logo.png"));
            copy(icon, new File(root, loader + "/src/main/resources/assets/pixlsky/icon.png"));
        }

        // vanilla resource pack: 512px clouds -> each texel = 6 blocks, chunky 4px (24-block) steps
        File pack = new File(root, "dist/vanilla-resource-pack");
        writeCloudTexture(new File(pack, "assets/minecraft/textures/environment/clouds.png"), 512, 4, 0.56f);

        File packPng = new File(root, "pack-tmp.png");
        writeLogo(packPng, 128);
        copy(packPng, new File(pack, "pack.png"));

        writeText(new File(pack, "pack.mcmeta"),
                "{\"pack\":{\"pack_format\":34,\"supported_formats\":[34,104],\"description\":\"PixlSky - crisper blocky clouds for vanilla Minecraft (no mod loader needed).\"}}");

        // CurseForge project logo
        copy(logo, new File(root, "dist/curseforge-kit/logo.png"));

        // tidy temp files
        for (File f : new File[]{logo, icon, packPng}) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        System.out.println("textures generated");
    }
}
