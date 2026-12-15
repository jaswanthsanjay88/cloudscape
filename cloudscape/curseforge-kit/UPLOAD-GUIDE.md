# Publishing PixlSky to CurseForge

A step-by-step guide for uploading this kit under **your own account and name**.

## Before you start

1. **Name check.** Project name: **PixlSky** (`pixlsky`). This kit is an
   original work; keep its identity consistent across CurseForge/Modrinth.
2. **License.** The code ships as MIT (see `LICENSE`). CurseForge will ask for
   the license when you create the project — select MIT and keep the file in your
   repository/upload.
3. **Cover art.** Use `dist/curseforge-kit/logo.png` (512x512).

## Create the project

1. Log in at curseforge.com → **Create Project** (top right).
2. Project name: **PixlSky**.
3. Project type: **Minecraft Mods**.
4. Summary: "Volumetric, blocky, drifting 3D clouds. Client-side,
   config-friendly, OptiFine-aware."
5. Save, then open **Files → Upload File**.

## Upload the files

CurseForge allows multiple loader builds in one project; tag each file with its
loader and Minecraft version so users are offered the right one.

| file | loader | game version | java |
|---|---|---|---|
| `dist/pixlsky-fabric-26.4-1.0.0.jar` | Fabric | 26.4 | 25 |
| `dist/pixlsky-fabric-26.3-1.0.0.jar` | Fabric | 26.3 | 25 |
| `dist/pixlsky-fabric-1.21.1-1.0.0.jar` | Fabric | 1.21.1 | 21 |
| `dist/pixlsky-forge-1.21.1-1.0.0.jar` | Forge | 1.21.1 | 21 |

For each upload:
1. **File type**: Release.
2. **Game versions**: tick the matching Minecraft version and loader (Fabric / Forge).
3. **Display name**: `1.0.0 — 26.4 (Fabric)` / `1.0.0 — 1.21.1 (Forge)` / etc.
4. Paste the changelog.
5. Upload.

## Project description

Open the project's **Description** editor and paste the contents of
`description.md`. It is written in Markdown/HTML-safe form and includes a
feature list, install steps, config table, and the OptiFine note.

## Versioning policy

- Patch bumps (config/bugfix): 1.0.x
- New Minecraft version ports: bump minor (1.1.0 for new MC versions, etc.)
- Rebuild jars from source (`README.md` → Build from source) for any change.

## After upload

- Enable **Related projects** → mention that the vanilla texture pack
  (`PixlSky-Vanilla-Clouds-1.0.0.zip`) is included for no-loader players (or
  upload it as a separate "Resource Pack" project for better discoverability).
- Turn on **analytics** and check the "relations" tab after the first downloads.
