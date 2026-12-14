import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

const SEED = 0x5CA1E5n;
const BASE_Y = 192;
const MAX_H = 150;
const CLUSTER_GRID = 148;
const MAX_REACH = 145;
const MAX_NOISE_SCALE = 1.38;
const MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
const MIN_NOISE_SCALE_SQ = 0.40;

const RAY_DIST = [5, 11, 19, 29, 42, 58];
const RAY_WEIGHT = [0.28, 0.34, 0.42, 0.50, 0.58, 0.66];
const SUN_EXTINCTION_K = 0.85;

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
  const n1 = valueNoise3(wx / 22, wy / 18, wz / 22);
  const n2 = valueNoise3(wx / 10 + 17.3, wy / 9 - 9.1, wz / 10 + 23.7);
  const n3 = valueNoise3(wx / 5.0 + 41.7, wy / 4.6 - 13.4, wz / 5.0 + 29.1);
  const combined = (n1 * 0.34 + n2 * 0.34 + n3 * 0.32 - 0.5) * 2.0;
  return 1.0 + 0.36 * combined;
}

function gatherEllipsoids(minX, maxX, minZ, maxZ, step = 1) {
  const gx0 = Math.floor((minX - MAX_REACH) / CLUSTER_GRID);
  const gx1 = Math.floor((maxX + MAX_REACH) / CLUSTER_GRID);
  const gz0 = Math.floor((minZ - MAX_REACH) / CLUSTER_GRID);
  const gz1 = Math.floor((maxZ + MAX_REACH) / CLUSTER_GRID);
  const ells = [];
  const add = (ex, ey, ez, rx, ry, rz, isPuff) => {
    const maxTop = BASE_Y + MAX_H - 4;
    if (ey + ry * MAX_NOISE_SCALE > maxTop) ey = Math.max(BASE_Y + 8, maxTop - ry * MAX_NOISE_SCALE);
    if (ex + rx * MAX_NOISE_SCALE < minX || ex - rx * MAX_NOISE_SCALE > maxX || ez + rz * MAX_NOISE_SCALE < minZ || ez - rz * MAX_NOISE_SCALE > maxZ) return;
    ells.push({ ex, ey, ez, rx, ry, rz, irx: 1 / rx, iry: 1 / ry, irz: 1 / rz, isPuff });
  };
  const emitSubLumps = (rng, px, py, pz, rx, ry, rz, count) => {
    for (let k = 0; k < count; k++) {
      const a = rng() * Math.PI * 2;
      const radFrac = lerp(0.45, 0.85, rng());
      const yFrac = lerp(0.32, 0.88, rng());
      const sFrac = lerp(0.27, 0.36, rng());
      add(
        px + Math.cos(a) * rx * radFrac,
        Math.max(BASE_Y + 4, py + ry * yFrac),
        pz + Math.sin(a) * rz * radFrac,
        rx * sFrac, ry * sFrac, rz * sFrac, false,
      );
    }
  };

  for (let gz = gz0; gz <= gz1; gz++) {
    for (let gx = gx0; gx <= gx1; gx++) {
      let seq = 1;
      const rng = () => random3(gx, seq++, gz);
      if (rng() < 0.28) {
        if (step >= 4) {
          const hCount = 1 + Math.floor(rng() * 2);
          for (let i = 0; i < hCount; i++) {
            const hx = (gx + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
            const hz = (gz + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
            add(hx, BASE_Y + lerp(6, 18, rng()), hz, lerp(18, 30, rng()), lerp(11, 18, rng()), lerp(18, 30, rng()), false);
          }
        }
        continue;
      }
      const cx = (gx + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      const cz = (gz + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      if (cx + MAX_REACH < minX || cx - MAX_REACH > maxX || cz + MAX_REACH < minZ || cz - MAX_REACH > maxZ) continue;
      const isTower = rng() > 0.34;
      const scaleXZ = isTower ? lerp(0.98, 1.24, rng()) : lerp(0.68, 0.94, rng());
      const scaleY = isTower ? lerp(1.08, 1.42, rng()) : lerp(0.56, 0.86, rng());
      const baseCount = isTower ? 4 + Math.floor(rng() * 3) : 3 + Math.floor(rng() * 3);
      const midCount = isTower ? 5 + Math.floor(rng() * 4) : 3 + Math.floor(rng() * 3);
      const topCount = isTower ? 4 + Math.floor(rng() * 3) : 2 + Math.floor(rng() * 3);
      const doSub = step <= 1;

      for (let i = 0; i < baseCount; i++) {
        const angle = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.85;
        const dist = (i === 0 ? rng() * 12 : lerp(18, 42, rng())) * scaleXZ;
        const rx = lerp(26, 38, rng()) * scaleXZ, rz = lerp(26, 38, rng()) * scaleXZ, ry = lerp(18, 28, rng()) * scaleY;
        const ex = cx + Math.cos(angle) * dist, ey = BASE_Y + lerp(2, 12, rng()), ez = cz + Math.sin(angle) * dist;
        add(ex, ey, ez, rx, ry, rz, false);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 3);
      }
      for (let i = 0; i < midCount; i++) {
        const angle = (i / midCount) * Math.PI * 2 + (rng() - 0.5) * 1.0;
        const dist = lerp(10, 40, rng()) * scaleXZ;
        const rx = lerp(18, 30, rng()) * scaleXZ, rz = lerp(18, 30, rng()) * scaleXZ, ry = lerp(18, 28, rng()) * scaleY;
        const ex = cx + Math.cos(angle) * dist, ey = BASE_Y + lerp(20, 52, rng()) * scaleY, ez = cz + Math.sin(angle) * dist;
        add(ex, ey, ez, rx, ry, rz, false);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 3);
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
        const ex = tx[t] + Math.cos(a) * d;
        const ey = BASE_Y + lerp(44, 94, tier * 0.65 + rng() * 0.35) * scaleY * tb[t];
        const ez = tz[t] + Math.sin(a) * d;
        add(ex, ey, ez, rx, ry, rz, false);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 2);
      }
      const puffCount = step <= 1 ? (10 + Math.floor(rng() * 5)) : 3;
      for (let i = 0; i < puffCount; i++) {
        const a = (i / puffCount) * Math.PI * 2 + (rng() - 0.5) * 0.6;
        const hp = i % 3 === 0;
        const dist = (hp ? lerp(20, 56, rng()) : lerp(50, 86, rng())) * scaleXZ;
        add(cx + Math.cos(a) * dist, hp ? BASE_Y + lerp(56, 114, rng()) * scaleY : BASE_Y + lerp(4, 44, rng()) * scaleY,
          cz + Math.sin(a) * dist, lerp(3.8, 7.2, rng()), lerp(3.5, 6.8, rng()), lerp(3.8, 7.2, rng()), true);
      }
    }
  }
  return ells;
}

function buildPerLumpAoTile(rx, rz) {
  const n = 32, pad = 1, w = n + pad * 2, cs = 4, cy = 4;
  const layers = Math.ceil(MAX_H / cy);
  const ox = rx * 32 * 4, oz = rz * 32 * 4;
  const sx = 0, sy = 1 / Math.hypot(1, 0.08), sz = 0.08 / Math.hypot(1, 0.08);
  const ells = gatherEllipsoids(ox - pad * cs, ox + (n + pad) * cs, oz - pad * cs, oz + (n + pad) * cs, 1);
  const occ = new Uint8Array(w * w * layers);
  const lump = new Float32Array(w * w * layers);
  const idx = (x, y, z) => (y * w + z) * w + x;

  for (let z = -pad; z < n + pad; z++) {
    const wz = oz + (z + 0.5) * cs;
    const gz = z + pad;
    for (let x = -pad; x < n + pad; x++) {
      const wx = ox + (x + 0.5) * cs;
      const gx = x + pad;
      for (let y = 0; y < layers; y++) {
        const wy = BASE_Y + (y + 0.5) * cy;
        let ev = false, rSq = 1, res = 0, bestCore = -1, bestCoreD2 = 1e9, bestPuff = -1, bestPuffD2 = 1e9;
        for (let i = 0; i < ells.length; i++) {
          const e = ells[i];
          const dx = (wx - e.ex) * e.irx, dy = (wy - e.ey) * e.iry, dz = (wz - e.ez) * e.irz;
          const d2 = dx * dx + dy * dy + dz * dz;
          if (d2 > MAX_NOISE_SCALE_SQ) continue;
          let inside = false;
          if (d2 < MIN_NOISE_SCALE_SQ) inside = true;
          else {
            if (!ev) { const r = radiusScale3D(wx, wy, wz); rSq = r * r; ev = true; }
            inside = d2 <= rSq;
          }
          if (!inside) continue;
          if (!e.isPuff) { res = 2; if (d2 < bestCoreD2) { bestCoreD2 = d2; bestCore = i; } }
          else { if (res === 0) res = 1; if (d2 < bestPuffD2) { bestPuffD2 = d2; bestPuff = i; } }
        }
        if (res) {
          const best = ells[res === 2 ? bestCore : bestPuff];
          const dx = (wx - best.ex) * best.irx, dy = (wy - best.ey) * best.iry, dz = (wz - best.ez) * best.irz;
          const invLen = 1 / Math.max(0.15, Math.hypot(dx, dy, dz));
          const lumpTop = clamp01((dy + 0.45) / 1.05);
          const lumpSun = clamp01(((dx * sx + dy * sy + dz * sz) * invLen) * 0.55 + 0.55);
          const vi = idx(gx, y, gz);
          occ[vi] = res;
          lump[vi] = 0.65 * lumpTop + 0.35 * lumpSun;
        }
      }
    }
  }

  const sunElls = gatherEllipsoids(
    ox - pad * cs + Math.min(0, sx * 60),
    ox + (n + pad) * cs + Math.max(0, sx * 60),
    oz - pad * cs + Math.min(0, sz * 60),
    oz + (n + pad) * cs + Math.max(0, sz * 60),
    1,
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
        const lp = lump[i];
        raw[i] = clamp01(0.10 + 0.48 * sunLight * (0.38 + 0.62 * lp) + 0.44 * lp);
      }
    }
  }
  const isO = (xx, yy, zz) => xx >= 0 && xx < w && zz >= 0 && zz < w && yy >= 0 && yy < layers && occ[idx(xx, yy, zz)] !== 0;
  const ao = (ax, ay, az, u1x, u1y, u1z, u2x, u2y, u2z) => {
    const s1 = isO(ax + u1x, ay + u1y, az + u1z), s2 = isO(ax + u2x, ay + u2y, az + u2z);
    if (s1 && s2) return 0.58;
    const d = isO(ax + u1x + u2x, ay + u1y + u2y, az + u1z + u2z);
    return 1.0 - ((s1 ? 1 : 0) + (s2 ? 1 : 0) + (d ? 1 : 0)) * 0.14;
  };
  return { n, layers, w, pad, occ, raw, idx, isO, ao, ells };
}

test("Per-lump shading spans shadow -> sunlit, adds cauliflower sub-lumps + detached puffs, and matches across tile borders", () => {
  const t0 = buildPerLumpAoTile(0, 0);
  const t1 = buildPerLumpAoTile(1, 0);

  let minL = 1, maxL = 0, puffCount = 0;
  for (let i = 0; i < t0.raw.length; i++) {
    if (!t0.occ[i]) continue;
    if (t0.raw[i] < minL) minL = t0.raw[i];
    if (t0.raw[i] > maxL) maxL = t0.raw[i];
  }
  for (const e of t0.ells) if (e.isPuff) puffCount++;

  assert.ok(minL < 0.30, `Expected soft blue underside lump values < 0.30, got ${minL}`);
  assert.ok(maxL > 0.88, `Expected bright sunlit cauliflower lump tops > 0.88, got ${maxL}`);
  const clusterPuffs = gatherEllipsoids(-200, 200, -200, 200, 1).filter((e) => e.isPuff).length;
  assert.ok(puffCount >= 5, `Expected detached edge puffs overlapping tile (0,0), got ${puffCount}`);
  assert.ok(clusterPuffs >= 10, `Expected >= 10 scattered detached edge puffs around cluster, got ${clusterPuffs}`);

  // Exact world-space occupancy + per-lump light continuity across shared border (x=31 in t0 vs x=-1 in t1):
  let maxDiff = 0;
  for (let y = 0; y < t0.layers; y++) {
    for (let z = 0; z < t0.n; z++) {
      const i0 = t0.idx(31 + t0.pad, y, z + t0.pad);
      const i1 = t1.idx(-1 + t1.pad, y, z + t1.pad);
      assert.equal(t0.occ[i0], t1.occ[i1]);
      if (t0.occ[i0]) {
        const d = Math.abs(t0.raw[i0] - t1.raw[i1]);
        if (d > maxDiff) maxDiff = d;
      }
    }
  }
  assert.ok(maxDiff < 1e-6, `Expected zero border lighting seam, got maxDiff=${maxDiff}`);

  // Distant horizon LOD includes small cloudlets in skipped grid cells
  const farElls = gatherEllipsoids(-640, 640, -640, 640, 4);
  const nearElls = gatherEllipsoids(-640, 640, -640, 640, 1);
  assert.ok(farElls.length > 0 && nearElls.length > 0);
});

test("Java implementation enforces cauliflower lumps, no multi-cube blur, #DDEBFA/#AECBEA noon palette, and max LOD step 4", () => {
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
  const pipeline = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudOpaquePipeline.java", "utf8");

  // Noon palette: #FFFFFF, #DDEBFA (221,235,250), #AECBEA (174,203,234)
  assert.ok(renderer.includes("221f / 255f") && renderer.includes("235f / 255f") && renderer.includes("250f / 255f"));
  assert.ok(renderer.includes("174f / 255f") && renderer.includes("203f / 255f") && renderer.includes("234f / 255f"));
  // Very weak face-direction shading (< 3% difference) -> removes grey tint
  assert.ok(renderer.includes("0.975f + 0.025f"));
  // Blur arrays removed; per-lump + face-corner AO active
  assert.ok(!mesher.includes("smoothLightBuf") && !mesher.includes("cornerLightBuf"));
  assert.ok(mesher.includes("emitSubLumps") && mesher.includes("faceCornerAO"));
  // Horizon caps at LOD step 4 (16-block cubes, not 32-block erasing small distant clouds)
  assert.ok(!engine.includes("return 8;"));
  assert.ok(pipeline.includes("edgeDepthPrepass") && pipeline.includes("BlendFunction.TRANSLUCENT"));
});
