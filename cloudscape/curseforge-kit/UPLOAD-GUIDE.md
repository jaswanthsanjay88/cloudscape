# Publishing Cloudscape to CurseForge

A step-by-step guide for uploading this kit under **your own account and name**.

## Before you start

1. **Name check.** Search CurseForge for the name you want. Do **not** reuse the
   "Create: Sky" name and do not prefix with "Create:" — that prefix implies a
   relationship with the Create mod's authors. This kit is an original work; keep
   its identity original too.
2. **License.** The code ships as MIT (see `LICENSE`). CurseForge will ask for
   the license when you create the project — select MIT and keep the file in your
   repository/upload.
3. **Cover art.** Use `dist/curseforge-kit/logo.png` (512x512) or make your own.

## Create the project

1. Log in at curseforge.com → **Create Project** (top right).
2. Project name: your chosen name (e.g. *Cloudscape*).
3. Project type: **Minecraft Mods**.
4. Summary: "Large, blocky, drifting 3D clouds. Client-side, config-friendly,
   OptiFine-aware."
5. Save, then open **Files → Upload File**.

## Upload the files

CurseForge allows multiple loader builds in one project; tag each file with its
loader so users are offered the right one.

| file | loader | game version | java |
|---|---|---|---|
| `dist/cloudscape-forge-1.21.1-1.0.0.jar` | Forge | 1.21.1 | 21 |
| `dist/cloudscape-fabric-1.21.1-1.0.0.jar` | Fabric | 1.21.1 | 21 |

For each upload:
1. **File type**: Release.
2. **Game versions**: tick 1.21.1; tick the matching loader (Forge / Fabric).
3. **Display name**: `1.0.0 — 1.21.1 (Forge)` / `(Fabric)`.
4. Paste the changelog (short: "Initial release").
5. Upload.

## Project description

Open the project's **Description** editor and paste the contents of
`description.md`. It is written in Markdown/HTML-safe form and includes a
feature list, install steps, config table, and the OptiFine note.

## Versioning policy

- Patch bumps (config/bugfix): 1.0.x
- New Minecraft version ports: bump minor (1.1.0 for 1.21.3, etc.) — note that
  Forge stops at 1.21.1; port 1.21.3+ builds to **NeoForge** instead.
- Rebuild both jars from source (`README.md` → Build from source) for any change.

## After upload

- Enable **Related projects** → mention that the vanilla texture pack is
  included for no-loader players (or upload it as a separate "Resource Pack"
  project for better discoverability).
- Turn on **analytics** and check the "relations" tab after the first downloads.
