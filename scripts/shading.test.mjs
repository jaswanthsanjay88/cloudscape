import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

const SEED = 0x5CA1E5n;
const BASE_Y = 192;
const MAX_H = 150;
const CLUSTER_GRID = 148;
const MAX_REACH = 145;
const MAX_NOISE_SCALE = 1.32;
const MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
const MIN_NOISE_SCALE_SQ = 0.50;

const RAY_DIST = [5, 11, 19, 29, 42, 58, 78];
const RAY_WEIGHT = [0.26, 0.32, 0.40, 0.48, 0.56, 0.64, 0.72];
const SUN_EXTINCTION_K = 1.05;
const MERGE_LIGHT_TOL = 0.018;

function imul64(a, b) {
  return BigInt.asUintN(64, a * b);
}
function random3(x, y, z) {
  let h = BigInt.asUintN(
    64,
    SEED ^
      imul64(BigInt(x), 0x9E3779B97F4A7C15n) ^
      imul64(BigInt(y), 0xC2B2AE3D27D4EB4Fn) ^
      imul64(BigInt(z), 0x165667B19E3779F9n),
  );
  h ^= h >> 33n;
  h = imul64(h, 0xFF51AFD7ED558CCDn);
  h ^= h >> 33n;
  h = imul64(h, 0xC4CEB9FE1A85EC53n);
  h ^= h >> 33n;
  return Number((h >> 40n) & 0xFFFFFFn) / (1 << 24);
}
const lerp = (a, b, t) => a + (b - a) * t;
const clamp01 = (v) => (v < 0 ? 0 : v > 1 ? 1 : v);
const fade = (t) => t * t * t * (t * (t * 6 - 15) + 10);
const smoothstep = (e0, e1, v) => {
  const t = clamp01((v - e0) / (e1 - e0));
  return t * t * (3 - 2 * t);
};

function valueNoise3(x, y, z) {
  const x0 = Math.floor(x), y0 = Math.floor(y), z0 = Math.floor(z);
  const fx = fade(x - x0), fy = fade(y - y0), fz = fade(z - z0);
  const a = lerp(
    lerp(random3(x0, y0, z0), random3(x0 + 1, y0, z0), fx),
    lerp(random3(x0, y0 + 1, z0), random3(x0 + 1, y0 + 1, z0), fx),
    fy,
  );
  const b = lerp(
    lerp(random3(x0, y0, z0 + 1), random3(x0 + 1, y0, z0 + 1), fx),
    lerp(random3(x0, y0 + 1, z0 + 1), random3(x0 + 1, y0 + 1, z0 + 1), fx),
    fy,
  );
  return lerp(a, b, fz);
}

function radiusScale3D(wx, wy, wz) {
  const n1 = valueNoise3(wx / 26, wy / 22, wz / 26);
  const n2 = valueNoise3(wx / 12 + 17.3, wy / 11 - 9.1, wz / 12 + 23.7);
  const combined = (n1 * 0.65 + n2 * 0.35 - 0.5) * 2.0;
  return 1.0 + 0.27 * combined;
}

function gatherEllipsoids(minX, maxX, minZ, maxZ) {
  const gx0 = Math.floor((minX - MAX_REACH) / CLUSTER_GRID);
  const gx1 = Math.floor((maxX + MAX_REACH) / CLUSTER_GRID);
  const gz0 = Math.floor((minZ - MAX_REACH) / CLUSTER_GRID);
  const gz1 = Math.floor((maxZ + MAX_REACH) / CLUSTER_GRID);
  const ells = [];
  for (let gz = gz0; gz <= gz1; gz++) {
    for (let gx = gx0; gx <= gx1; gx++) {
      let seq = 1;
      const rng = () => random3(gx, seq++, gz);
      if (rng() < 0.28) continue;
      const cx = (gx + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      const cz = (gz + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      if (cx + MAX_REACH < minX || cx - MAX_REACH > maxX || cz + MAX_REACH < minZ || cz - MAX_REACH > maxZ) continue;
      const add = (ex, ey, ez, rx, ry, rz, isPuff) => {
        const maxTop = BASE_Y + MAX_H - 4;
        if (ey + ry * MAX_NOISE_SCALE > maxTop) ey = Math.max(BASE_Y + 8, maxTop - ry * MAX_NOISE_SCALE);
        if (ex + rx * MAX_NOISE_SCALE < minX || ex - rx * MAX_NOISE_SCALE > maxX || ez + rz * MAX_NOISE_SCALE < minZ || ez - rz * MAX_NOISE_SCALE > maxZ) return;
        ells.push({ ex, ey, ez, rx, ry, rz, irx: 1 / rx, iry: 1 / ry, irz: 1 / rz, isPuff });
      };
      const isTower = rng() > 0.34;
      const scaleXZ = isTower ? lerp(0.98, 1.24, rng()) : lerp(0.68, 0.94, rng());
      const scaleY = isTower ? lerp(1.08, 1.42, rng()) : lerp(0.56, 0.86, rng());
      const baseCount = isTower ? 4 + Math.floor(rng() * 3) : 3 + Math.floor(rng() * 3);
      const midCount = isTower ? 5 + Math.floor(rng() * 4) : 3 + Math.floor(rng() * 3);
      const topCount = isTower ? 4 + Math.floor(rng() * 3) : 2 + Math.floor(rng() * 3);
      for (let i = 0; i < baseCount; i++) {
        const angle = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.85;
        const dist = (i === 0 ? rng() * 12 : lerp(18, 42, rng())) * scaleXZ;
        add(cx + Math.cos(angle) * dist, BASE_Y + lerp(2, 12, rng()), cz + Math.sin(angle) * dist,
          lerp(26, 38, rng()) * scaleXZ, lerp(18, 28, rng()) * scaleY, lerp(26, 38, rng()) * scaleXZ, false);
      }
      for (let i = 0; i < midCount; i++) {
        const angle = (i / midCount) * Math.PI * 2 + (rng() - 0.5) * 1.0;
        const dist = lerp(10, 40, rng()) * scaleXZ;
        add(cx + Math.cos(angle) * dist, BASE_Y + lerp(20, 52, rng()) * scaleY, cz + Math.sin(angle) * dist,
          lerp(18, 30, rng()) * scaleXZ, lerp(18, 28, rng()) * scaleY, lerp(18, 30, rng()) * scaleXZ, false);
      }
      const turretCount = isTower ? 2 + Math.floor(rng() * 2) : 1 + Math.floor(rng() * 2);
      const tx = [], tz = [], tb = [];
      for (let t = 0; t < turretCount; t++) {
        const a = (t / turretCount) * Math.PI * 2 + rng() * 1.4;
        const d = (t === 0 ? rng() * 14 : lerp(18, 34, rng())) * scaleXZ;
        tx.push(cx + Math.cos(a) * d);
        tz.push(cz + Math.sin(a) * d);
        tb.push(t === 0 ? 1.0 : lerp(0.65, 0.90, rng()));
      }
      const tiers = Math.max(1, Math.floor((topCount + turretCount - 1) / turretCount));
      for (let i = 0; i < topCount; i++) {
        const t = i % turretCount;
        const tier = Math.floor(i / turretCount) / tiers;
        const a = rng() * Math.PI * 2;
        const d = lerp(0, 14 * (1 - 0.35 * tier), rng()) * scaleXZ;
        const rx = lerp(13, 23, rng()) * scaleXZ * (1 - 0.20 * tier);
        const rz = lerp(13, 23, rng()) * scaleXZ * (1 - 0.20 * tier);
        const ry = lerp(13, 23, rng()) * scaleY * (1 - 0.14 * tier);
        add(tx[t] + Math.cos(a) * d, BASE_Y + lerp(44, 94, tier * 0.65 + rng() * 0.35) * scaleY * tb[t],
          tz[t] + Math.sin(a) * d, rx, ry, rz, false);
      }
      const puffCount = 3 + Math.floor(rng() * 3);
      for (let i = 0; i < puffCount; i++) {
        const a = rng() * Math.PI * 2;
        const hp = i <= 1 && rng() > 0.38;
        const dist = (hp ? lerp(18, 48, rng()) : lerp(52, 82, rng())) * scaleXZ;
        add(cx + Math.cos(a) * dist, hp ? BASE_Y + lerp(64, 102, rng()) * scaleY : BASE_Y + lerp(6, 36, rng()) * scaleY,
          cz + Math.sin(a) * dist, lerp(6, 12, rng()), lerp(6, 11, rng()), lerp(6, 12, rng()), true);
      }
    }
  }
  return ells;
}

function buildCornerLightTile(rx, rz) {
  const n = 32, pad = 2, w = n + pad * 2, cs = 4, cy = 4;
  const layers = Math.ceil(MAX_H / cy);
  const ox = rx * 32 * 4, oz = rz * 32 * 4;
  const sx = 0, sy = 1 / Math.hypot(1, 0.08), sz = 0.08 / Math.hypot(1, 0.08);
  const ells = gatherEllipsoids(ox - pad * cs, ox + (n + pad) * cs, oz - pad * cs, oz + (n + pad) * cs);
  const occ = new Uint8Array(w * w * layers);
  const colMin = new Int32Array(w * w).fill(layers);
  const colMax = new Int32Array(w * w).fill(-1);
  const idx = (x, y, z) => (y * w + z) * w + x;

  for (let z = -pad; z < n + pad; z++) {
    const wz = oz + (z + 0.5) * cs;
    const gz = z + pad;
    for (let x = -pad; x < n + pad; x++) {
      const wx = ox + (x + 0.5) * cs;
      const gx = x + pad;
      const cIdx = gz * w + gx;
      for (let y = 0; y < layers; y++) {
        const wy = BASE_Y + (y + 0.5) * cy;
        let ev = false, rSq = 1, res = 0;
        for (const e of ells) {
          const dx = (wx - e.ex) * e.irx, dy = (wy - e.ey) * e.iry, dz = (wz - e.ez) * e.irz;
          const d2 = dx * dx + dy * dy + dz * dz;
          if (d2 > MAX_NOISE_SCALE_SQ) continue;
          if (d2 < MIN_NOISE_SCALE_SQ) { if (!e.isPuff) { res = 2; break; } res = 1; continue; }
          if (!ev) { const r = radiusScale3D(wx, wy, wz); rSq = r * r; ev = true; }
          if (d2 <= rSq) { if (!e.isPuff) { res = 2; } else if (res === 0) res = 1; }
        }
        if (res) {
          occ[idx(gx, y, gz)] = res;
          if (y < colMin[cIdx]) colMin[cIdx] = y;
          if (y > colMax[cIdx]) colMax[cIdx] = y;
        }
      }
    }
  }

  const sunElls = gatherEllipsoids(
    ox - pad * cs + Math.min(0, sx * 80),
    ox + (n + pad) * cs + Math.max(0, sx * 80),
    oz - pad * cs + Math.min(0, sz * 80),
    oz + (n + pad) * cs + Math.max(0, sz * 80),
  );
  const raw = new Float32Array(w * w * layers);
  for (let y = 0; y < layers; y++) {
    const wy = BASE_Y + (y + 0.5) * cy;
    for (let gz = 0; gz < w; gz++) {
      const wz = oz + (gz - pad + 0.5) * cs;
      for (let gx = 0; gx < w; gx++) {
        const i = idx(gx, y, gz);
        if (!occ[i]) continue;
        const wx = ox + (gx - pad + 0.5) * cs;
        let filled = 0;
        for (let s = 0; s < RAY_DIST.length; s++) {
          const px = wx + sx * RAY_DIST[s], py = wy + sy * RAY_DIST[s], pz = wz + sz * RAY_DIST[s];
          if (py < BASE_Y) continue;
          let minD2 = 100;
          for (const e of sunElls) {
            const dx = (px - e.ex) * e.irx, dy = (py - e.ey) * e.iry, dz = (pz - e.ez) * e.irz;
            const d2 = dx * dx + dy * dy + dz * dz;
            if (d2 < minD2) minD2 = d2;
          }
          if (minD2 < 1.35) filled += smoothstep(1.16, 0.48, Math.sqrt(minD2)) * RAY_WEIGHT[s];
        }
        const sunLight = Math.exp(-SUN_EXTINCTION_K * filled);
        const cIdx = gz * w + gx;
        const hCloud = clamp01((wy - BASE_Y) / 115);
        const span = Math.max(cy, (colMax[cIdx] - colMin[cIdx] + 1) * cy);
        const hLocal = clamp01((wy - (BASE_Y + colMin[cIdx] * cy)) / span);
        const ambient = 0.05 + 0.19 * hCloud + 0.13 * hLocal;
        raw[i] = clamp01(ambient + sunLight * (1.0 - ambient) * 0.98);
      }
    }
  }

  const smooth = new Float32Array(w * w * layers);
  for (let y = 0; y < layers; y++) {
    for (let gz = 1; gz < w - 1; gz++) {
      for (let gx = 1; gx < w - 1; gx++) {
        const i = idx(gx, y, gz);
        if (!occ[i]) continue;
        let sum = raw[i] * 4, wtSum = 4;
        for (let dy = -1; dy <= 1; dy++) {
          const ny = y + dy;
          if (ny < 0 || ny >= layers) continue;
          for (let dz = -1; dz <= 1; dz++) {
            for (let dx = -1; dx <= 1; dx++) {
              if (!dx && !dy && !dz) continue;
              const ni = idx(gx + dx, ny, gz + dz);
              if (occ[ni]) {
                const d2 = dx * dx + dy * dy + dz * dz;
                const wt = d2 === 1 ? 2.0 : d2 === 2 ? 1.2 : 0.7;
                sum += raw[ni] * wt;
                wtSum += wt;
              }
            }
          }
        }
        smooth[i] = sum / wtSum;
      }
    }
  }

  const cw = n + 1;
  const corner = new Float32Array(cw * cw * (layers + 1));
  const cidx = (cx, cyi, cz) => (cyi * cw + cz) * cw + cx;
  for (let cyi = 0; cyi <= layers; cyi++) {
    for (let cz = 0; cz <= n; cz++) {
      for (let cx = 0; cx <= n; cx++) {
        let sum = 0, cnt = 0;
        for (let oy = 0; oy < 2; oy++) {
          const vy = cyi - 1 + oy;
          if (vy < 0 || vy >= layers) continue;
          for (let oz = 0; oz < 2; oz++) {
            for (let ox2 = 0; ox2 < 2; ox2++) {
              const vi = idx(cx + pad - 1 + ox2, vy, cz + pad - 1 + oz);
              if (occ[vi]) { sum += smooth[vi]; cnt++; }
            }
          }
        }
        corner[cidx(cx, cyi, cz)] = cnt > 0 ? sum / cnt : 0.5;
      }
    }
  }
  return { n, layers, cw, corner, cidx, occ, w, idx, pad };
}

test("Corner light field spans shadow -> sunlit smoothly and matches identically across tile border", () => {
  const t0 = buildCornerLightTile(0, 0);
  const t1 = buildCornerLightTile(1, 0);

  let minL = 1, maxL = 0;
  for (let i = 0; i < t0.corner.length; i++) {
    const v = t0.corner[i];
    if (v !== 0.5) {
      if (v < minL) minL = v;
      if (v > maxL) maxL = v;
    }
  }
  assert.ok(minL < 0.25, `Expected shaded underside corners < 0.25, got ${minL}`);
  assert.ok(maxL > 0.85, `Expected sunlit upper corners > 0.85, got ${maxL}`);

  // Exact tile seam continuity: cx=32 in tile (0,0) MUST equal cx=0 in tile (1,0) at every shared vertex!
  let maxDiff = 0;
  for (let cyi = 0; cyi <= t0.layers; cyi++) {
    for (let cz = 0; cz <= t0.n; cz++) {
      const a = t0.corner[t0.cidx(32, cyi, cz)];
      const b = t1.corner[t1.cidx(0, cyi, cz)];
      const d = Math.abs(a - b);
      if (d > maxDiff) maxDiff = d;
    }
  }
  assert.ok(maxDiff < 1e-6, `Expected zero tile-border lighting seam, got maxDiff=${maxDiff}`);
});

test("Java implementation matches exact palette hexes, weak <8% face shading, and depth pre-pass rules", () => {
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const pipeline = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudOpaquePipeline.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");

  // Noon palette: #FFFFFF, #E3EEFC (227,238,252), #B7CBEA (183,203,234)
  assert.ok(renderer.includes("227f / 255f") && renderer.includes("238f / 255f") && renderer.includes("252f / 255f"));
  assert.ok(renderer.includes("183f / 255f") && renderer.includes("203f / 255f") && renderer.includes("234f / 255f"));
  // Face bias spread < 8% (0.945..1.000 = 5.5%)
  assert.ok(renderer.includes("0.945f + 0.055f"));
  // Shapes kept untouched (148f grid, 150f height)
  assert.ok(mesher.includes("CLUSTER_GRID = 148f") && mesher.includes("MAX_CLOUD_HEIGHT = 150f"));
  // 70% edge puffs & depth pre-pass
  assert.ok(mesher.includes("EDGE_OPACITY = 0.70f"));
  assert.ok(pipeline.includes("edgeDepthPrepass") && pipeline.includes("BlendFunction.TRANSLUCENT"));
  // Sun relight cadence only when sun moved noticeably
  assert.ok(engine.includes("SUN_RELIGHT_DOT_THRESHOLD"));
});
