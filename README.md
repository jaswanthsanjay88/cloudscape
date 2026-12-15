# PixlSky

<p><img src="cloudscape/dist/curseforge-kit/logo.png" alt="PixlSky logo" width="96" /></p>

**Volumetric, blocky, drifting 3D clouds** for Minecraft — a client-side
replacement for the flat vanilla cloud layer. Works on **Fabric** (1.21.1, 26.3,
and 26.4), **Forge** (1.21.1), and even with **no mod loader at all** (vanilla
resource pack), and automatically steps aside when **OptiFine** is installed.

> Original work, MIT licensed. Not affiliated with, derived from, or endorsed by
> any existing cloud mod.

## Features

- **Volumetric 3D clouds** — multi-lump 3D cloud formations meshed on
  background worker threads with face culling and greedy quad merging. On
  Minecraft 26.4, clouds render at 4-block voxel resolution up close (`CELL = 4`,
  8-block LOD at distance) up to 240 blocks tall (`layers = 60`), with an
  opaque core pass and a depth-prepassed soft-edge pass (`70%` opacity).
- **Sunlit volumetric shading & AO** — 8-step sun transmittance marching,
  crevice ambient occlusion, and height-graded 3-stop lighting (`#AECBEA`
  shadow → `#DDEBFA` mid → `#FFFFFF` sunlit), with smooth horizon sky-fog
  blending from `700` to `2200` blocks.
- **Wind drift** — clouds drift smoothly across the sky (`windSpeed = 3.0`
  blocks/sec by default) without stretching voxel silhouettes.
- **Time & weather aware** — shifts smoothly across noon, sunset, and moonlit
  night, and darkens naturally under rain and thunder (`rainDarkening = 0.5`).
- **OptiFine-aware** — if OptiFine is detected, PixlSky stands aside
  automatically so the two never fight over cloud rendering. Override with
  `respectOptiFine = false` in config if you prefer PixlSky.
- **Zero server impact** — client-only; works on any vanilla or modded server.

## Install

### Fabric (MC 26.4 / 26.3 / 1.21.1)

1. Install [Fabric Loader](https://fabricmc.net/use) + matching
   [Fabric API](https://modrinth.com/mod/fabric-api).
2. Drop the matching jar from `cloudscape/dist/` into `.minecraft/mods/`:

| MC version | PixlSky jar | Java | Fabric API |
|---|---|---|---|
| 26.4 | `pixlsky-fabric-26.4-1.0.0.jar` | Java 25+ | `0.169.3+26.4` or later |
| 26.3 | `pixlsky-fabric-26.3-1.0.0.jar` | Java 25+ | `0.169.0+26.3` or later |
| 1.21.1 | `pixlsky-fabric-1.21.1-1.0.0.jar` | Java 21+ | `0.116.19+1.21.1` or later |

The **26.4** build uses the worker-meshed 3D density volume, opaque depth-writing
core pipeline, and depth-prepassed soft edges. The **26.3** build uses the
submit-based translucent quad renderer.

### Forge (MC 1.21.1)

1. Install [Forge 1.21.1](https://files.minecraftforge.net) (52.x, Java 21+).
2. Drop `pixlsky-forge-1.21.1-1.0.0.jar` into `.minecraft/mods/`.

### Vanilla (no mod loader)

1. Drop `PixlSky-Vanilla-Clouds-1.0.0.zip` into `.minecraft/resourcepacks/` and
   enable it in **Options → Resource Packs**.

Provides the blocky cloud texture style (512px `clouds.png` with 4px stepped
clusters) without requiring any mod loader — useful alongside OptiFine or
shader packs.

## Configuration

- **Fabric:** `config/pixlsky.json` (existing `cloudscape.json` is migrated
  automatically if present)
- **Forge (1.21.1):** `config/pixlsky-client.toml`

### Defaults (Fabric 26.4 / shared `CloudSettings`)

| Option | Default | What it does |
|---|---|---|
| `enabled` | `true` | Master switch |
| `baseY` | `192` | World Y of the bottom cloud layer |
| `cellSizeXZ` | `4` | Horizontal voxel size in blocks (`16` on Forge 1.21.1) |
| `cellSizeY` | `4` | Vertical voxel size in blocks (`8` on Forge 1.21.1) |
| `layers` | `60` | Vertical stack height in voxels (`5` on Forge 1.21.1) |
| `density` | `0.55` | Coverage threshold (higher = fewer clouds) |
| `cloudDistance` | `2200.0` | Render / sky-fog distance in blocks (`768.0` on Forge 1.21.1) |
| `windSpeed` | `3.0` | Cloud drift speed in blocks/sec |
| `alpha` | `1.0` | Base opacity (`opacity = 0.78` on Forge 1.21.1) |
| `rainDarkening` | `0.5` | Storm/rain darkening factor (`0..1`) |
| `nightBrightness` | `0.3` | Nighttime brightness multiplier |
| `respectOptiFine` | `true` | Auto-disable when OptiFine is present |
| `forceVanillaCloudsOff` | `true` | Force vanilla Clouds setting OFF while active |

## WebGL2 Preview & Verification

PixlSky includes a standalone browser WebGL2 preview (`index.html` + `server.mjs`)
matching the volumetric mesher and lighting reference across **Reference View**,
**Cloud Height**, **Overhead**, and **Day / Sunset / Night** presets:

```bash
npm run dev                     # starts preview on http://localhost:3000
npm run build                   # verifies Java source syntax & volumetric symbols
node --test scripts/shading.test.mjs
```

## Build Mods from Source

Source modules live under `cloudscape/`:

```bash
cd cloudscape/fabric-26.4 && gradle build   # JDK 25+, Gradle 9.8+ → pixlsky-fabric-26.4-1.0.0.jar
cd cloudscape/fabric-26.3 && gradle build   # JDK 25+, Gradle 9.8+ → pixlsky-fabric-26.3-1.0.0.jar
cd cloudscape/fabric      && gradle build   # JDK 21,  Gradle 8.8+ → pixlsky-fabric-1.21.1-1.0.0.jar
cd cloudscape/forge       && gradle build   # JDK 21,  Gradle 9.3+ → pixlsky-forge-1.21.1-1.0.0.jar
```

See `cloudscape/curseforge-kit/UPLOAD-GUIDE.md` for publishing details.

## License

MIT — see `cloudscape/LICENSE`.
