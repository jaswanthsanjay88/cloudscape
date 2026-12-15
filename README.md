# PixlSky

<p><img src="cloudscape/dist/curseforge-kit/logo.png" alt="PixlSky logo" width="96" /></p>

**Volumetric, blocky 3D clouds for Minecraft.**  
PixlSky replaces Minecraft's flat vanilla cloud layer with towering, wind-drifted
3D cloud formations shaded by sunlight, time of day, and weather — entirely
client-side.

> Original MIT-licensed implementation. Not affiliated with, derived from, or
> endorsed by any existing cloud mod.

---

## Why PixlSky

- **True 3D voxel volume** — Multi-lump cloud towers rise up to **240 blocks
  tall** (`layers = 60` at `4×4×4` voxel resolution on Minecraft 26.4), meshed
  off-thread with face culling, greedy quad merging, and **4/8-block LOD** so
  distant clouds stay light on FPS.
- **Volumetric sunlight & soft edges** — Every exposed voxel face computes an
  **8-step sun transmittance march** and **crevice ambient occlusion**, graded
  across a 3-stop sky palette (`#AECBEA` shadow → `#DDEBFA` mid → `#FFFFFF`
  sunlit). On 26.4, an opaque core pass pairs with a depth-prepassed `70%`
  soft-edge pass so inner faces never bleed through.
- **Horizon-blended distance** — Clouds extend out to **2200 blocks** and fade
  smoothly into the sky gradient from `700` to `2200` blocks instead of
  popping in or clipping harshly.
- **Dynamic sky & weather** — Shifts across noon, warm sunset, and moonlit
  night, and darkens naturally during rain and thunderstorms.
- **Smooth wind drift** — Clouds travel across the sky (`windSpeed = 3.0`
  blocks/sec by default) without stretching voxel shapes.
- **Shaders, Distant Horizons, Voxy & OptiFine support** — Zero-dependency
  compatibility hooks for **Iris / Oculus** shaders (shadow-pass guard,
  `RenderPipeline` mapping with `IrisProgram.CLOUDS` + vanilla fallback,
  shader-safe fog handling, and optional `yieldToShaderClouds`), **Distant
  Horizons** (auto-suppresses DH's built-in clouds via `DhApi` and extends the
  cloud horizon), **Voxy** (extends cloud horizon and coordinates with Voxy's
  LOD pass), and **OptiFine** (auto-yields unless overridden). Works on any
  vanilla or modded server without a server install.

---

## Downloads & Compatibility

| Platform / Loader | Minecraft | Artifact | Java | Notes |
|---|---|---|---|---|
| **Fabric** | `26.4` | `pixlsky-fabric-26.4-1.0.0.jar` | Java 25+ | Full volumetric 3D mesher + depth-prepassed soft edges; requires Fabric API `0.169.3+26.4`+ |
| **Fabric** | `26.3` | `pixlsky-fabric-26.3-1.0.0.jar` | Java 25+ | Submit-based translucent quad renderer; requires Fabric API `0.169.0+26.3`+ |
| **Fabric** | `1.21.1` | `pixlsky-fabric-1.21.1-1.0.0.jar` | Java 21+ | Classic 3D blocky cloud renderer; requires Fabric API `0.116.19+1.21.1`+ |
| **Forge** | `1.21.1` | `pixlsky-forge-1.21.1-1.0.0.jar` | Java 21+ | Forge `52.x` client build |
| **Vanilla (Resource Pack)** | `1.21.1+` | `PixlSky-Vanilla-Clouds-1.0.0.zip` | — | Chunky 512px `clouds.png` texture pack; no mod loader needed |

### Installation

- **Fabric / Forge:** Drop the matching `.jar` from `cloudscape/dist/` into
  `.minecraft/mods/`.
- **Vanilla Resource Pack:** Drop `PixlSky-Vanilla-Clouds-1.0.0.zip` into
  `.minecraft/resourcepacks/` and enable it in **Options → Resource Packs**.

---

## Configuration

- **Fabric:** `config/pixlsky.json` *(existing `cloudscape.json` configs are
  migrated automatically)*
- **Forge (1.21.1):** `config/pixlsky-client.toml`

| Option | Default | Description |
|---|---|---|
| `enabled` | `true` | Master toggle for PixlSky clouds |
| `baseY` | `192` | World Y height of the bottom cloud layer |
| `cellSizeXZ` | `4` | Horizontal voxel size in blocks (`16` on Forge 1.21.1) |
| `cellSizeY` | `4` | Vertical voxel size in blocks (`8` on Forge 1.21.1) |
| `layers` | `60` | Maximum cloud column stack height in voxels (`5` on Forge 1.21.1) |
| `density` | `0.55` | Cloud coverage threshold (higher = sparser clouds) |
| `cloudDistance` | `2200.0` | Render and sky-fog distance in blocks (`768.0` on Forge 1.21.1) |
| `windSpeed` | `3.0` | Drift speed in blocks per second |
| `alpha` | `1.0` | Base cloud opacity (`opacity = 0.78` on Forge 1.21.1) |
| `rainDarkening` | `0.5` | Storm and rain darkening factor (`0..1`) |
| `nightBrightness` | `0.3` | Nighttime brightness multiplier |
| `respectOptiFine` | `true` | Yield automatically when OptiFine is present |
| `forceVanillaCloudsOff` | `true` | Force vanilla Clouds OFF while PixlSky is active |
| `shaderSupport` | `true` | Enable Iris / Oculus compatibility (shadow-pass guard, pipeline mapping, shader-safe fog) |
| `yieldToShaderClouds` | `false` | Stand aside when a shaderpack is active so shaderpack clouds render instead |
| `distantHorizonsSupport` | `true` | Enable Distant Horizons LOD compatibility |
| `voxySupport` | `true` | Enable Voxy LOD compatibility |
| `disableLodModClouds` | `true` | Suppress Distant Horizons' built-in cloud layer while PixlSky renders |
| `lodCloudDistance` | `0.0` | Cloud distance override with DH/Voxy (`0` = auto-extend to `2200` on 26.x / `1536` on 1.21.1) |

---

## WebGL2 Browser Preview & Verification

Inspect the volumetric cloud geometry, horizon fog, and **Day / Sunset / Night**
lighting directly in your browser without launching Minecraft:

```bash
npm run dev                     # http://localhost:3000 (Reference View, Cloud Height, Overhead)
npm run build                   # verify Java sources and volumetric symbols
node --test scripts/shading.test.mjs
```

## Building Mods from Source

Source modules live in `cloudscape/`:

```bash
cd cloudscape/fabric-26.4 && gradle build   # JDK 25+, Gradle 9.8+ → pixlsky-fabric-26.4-1.0.0.jar
cd cloudscape/fabric-26.3 && gradle build   # JDK 25+, Gradle 9.8+ → pixlsky-fabric-26.3-1.0.0.jar
cd cloudscape/fabric      && gradle build   # JDK 21,  Gradle 8.8+ → pixlsky-fabric-1.21.1-1.0.0.jar
cd cloudscape/forge       && gradle build   # JDK 21,  Gradle 9.3+ → pixlsky-forge-1.21.1-1.0.0.jar
```

See [UPLOAD-GUIDE.md](cloudscape/curseforge-kit/UPLOAD-GUIDE.md) for CurseForge
publishing notes.

## License

MIT — see [LICENSE](cloudscape/LICENSE).
