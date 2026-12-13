# Cloudscape

**Large, blocky, drifting 3D clouds** for Minecraft 1.21.1 — a client-side
replacement for the flat vanilla cloud layer. Works on **Forge**, **Fabric**,
and even with **no loader at all** (vanilla resource pack), and stays out of the
way when **OptiFine** is installed.

> Original work, MIT licensed. Not affiliated with, derived from, or endorsed by
> any existing cloud mod.

## What you get

- **Big blocky clouds** — 12x12-block mega-cells with smoothed organic heights,
  face-culled solid quads, and per-face shading (bright tops, shaded undersides
  and sides) so clouds read as volume, not cards.
- **Wind drift** — clouds slide slowly along +X. The drift is quantized to
  block-sized steps with smooth sub-block easing, so the shape never stretches.
- **Localized weather tint** — clouds pale and darken under rain/thunder,
  brighten at noon, dim to moonlit blue at night.
- **Configurable** — region radius, wind speed, cell size, max layers, cloud
  distance and more (see below). Live-reloadable on Forge (`/reload`), reload-on-
  save on Fabric.
- **OptiFine-aware** — if OptiFine is detected, Cloudscape stands aside
  automatically so the two never fight over cloud rendering. Turn it back on
  with `respectOptiFine = false` in the config if you prefer Cloudscape.
- **Zero server impact** — client-only; works on vanilla servers.

## Install

### Forge
1. Install [Forge 1.21.1](https://files.minecraftforge.net) (52.x).
2. Drop `cloudscape-forge-1.21.1-1.0.0.jar` into `.minecraft/mods/`.

### Fabric
1. Install [Fabric Loader](https://fabricmc.net/use) (0.16+) +
   [Fabric API](https://modrinth.com/mod/fabric-api) for 1.21.1.
2. Drop `cloudscape-fabric-1.21.1-1.0.0.jar` into `.minecraft/mods/`.

### MC 26.3 / 26.4 (Fabric only)
For the new snapshot lines, use the matching jar from `dist/` with the
matching Fabric API build:

| MC version | Cloudscape jar | Fabric API |
|---|---|---|
| 26.3 | `cloudscape-fabric-26.3-1.0.0.jar` | `0.169.0+26.3` or later `+26.3` |
| 26.4 | `cloudscape-fabric-26.4-1.0.0.jar` | `0.169.3+26.4` or later `+26.4` |

Both need Java 25+ (bundled with the snapshot launcher profile). The 26.4
build uses a worker-meshed 3D density volume and an opaque depth-writing
pipeline. The 26.3 build retains the older translucent debug-quad renderer;
its OIT ("improved translucency") sorting is approximate, so the two snapshot
builds are not visually equivalent.

### Vanilla (no mods at all)
1. Zip or use `Cloudscape-Vanilla-Clouds-1.0.0.zip` as a resource pack.
2. Put it in `.minecraft/resourcepacks/` and enable it.

This gives you the blocky **texture** style of the mod (tiling 512px clouds.png
with chunky 4-block steps) without any code — a good fallback if you also run
OptiFine or shader packs.

## Configuration

Forge: `config/cloudscape-client.toml` · Fabric: `config/cloudscape.json`

| option | default | what it does |
|---|---|---|
| `enabled` | `true` | master switch |
| `respectOptiFine` | `true` | auto-disable when OptiFine is present |
| `regionRadius` | `12` | loaded region ring (clouds visible ≈ radius × 192 blocks) |
| `cellSize` | `12` | blocks per cloud "mega-cell" |
| `maxLayers` | `3` | stacked cloud layers per column |
| `windSpeed` | `1.0` | drift multiplier (blocks/sec ≈ 0.05 × this) |
| `cloudDistance` | `384.0` | render/fog distance in blocks |
| `cloudHeight` | `192.0` | Y of the lowest layer |

The 26.4 Fabric config starts with 4-block horizontal and vertical cells and
38 vertical steps (cloud tops vary up to about 150 blocks above the base).
Existing config values are preserved.

## Build from source

```
cd fabric && gradle build    # needs Gradle 8.8+  → cloudscape-fabric-1.21.1-1.0.0.jar
cd forge  && gradle build    # needs Gradle 9.3+ (ForgeGradle 7) → cloudscape-forge-1.21.1-1.0.0.jar
```

Snapshot lines (26.3 / 26.4) build from `fabric-26.3/` and `fabric-26.4/`
with Gradle 9.8+ and **JDK 25** (set `JAVA_HOME` to a JDK 25 install).
The 26.4 build compiles `mc-shared-26` (renderpearl draw path); the 26.3
build compiles `mc-shared-263` (submit-based path).

Requires JDK 21 (`JAVA_HOME` must point at it). Forge 1.21.1 mods build with
official mappings and ship as-is — Forge 52.x handles naming at runtime.
See `curseforge-kit/UPLOAD-GUIDE.md` for publishing.

## License

MIT — see `LICENSE`.
