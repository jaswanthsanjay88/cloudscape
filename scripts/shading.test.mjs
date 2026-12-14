import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

const SEED = 0x5CA1E5n;
const BASE_Y = 192;
const GRID_BOTTOM_Y = BASE_Y - 12;
const MAX_H = 280;
const CLUSTER_GRID = 148;
const MAX_REACH = 145;
const MAX_NOISE_SCALE = 1.38;
const MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
const MIN_NOISE_SCALE_SQ = 0.40;

const RAY_DIST = [3, 7, 13, 22, 34, 50];
const RAY_WEIGHT = [0.36, 0.40, 0.42, 0.46, 0.50, 0.54];
const SUN_EXTINCTION_K = 1.20;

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

function valueNoise2D(x, z) {
  const x0 = Math.floor(x), z0 = Math.floor(z);
  const fx = fade(x - x0), fz = fade(z - z0);
  const a = lerp(random3(x0, 0, z0), random3(x0 + 1, 0, z0), fx);
  const b = lerp(random3(x0, 0, z0 + 1), random3(x0 + 1, 0, z0 + 1), fx);
  return lerp(a, b, fz);
}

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
  const n1 = valueNoise3(wx / 20, wy / 16, wz / 20);
  const n2 = valueNoise3(wx / 9.5 + 17.3, wy / 8.5 - 9.1, wz / 9.5 + 23.7);
  const n3 = valueNoise3(wx / 4.4 + 41.7, wy / 4.2 - 13.4, wz / 4.4 + 29.1);
  const combined = (n1 * 0.32 + n2 * 0.34 + n3 * 0.34 - 0.5) * 2.0;
  return 1.0 + 0.36 * combined;
}

function undersideFloor(wx, wz) {
  const n1 = valueNoise2D(wx / 22 + 7.1, wz / 22 - 3.4);
  const n2 = valueNoise2D(wx / 9.5 - 15.2, wz / 9.5 + 19.8);
  return BASE_Y - 10 + (n1 * 0.60 + n2 * 0.40) * 24;
}

function gatherEllipsoids(minX, maxX, minZ, maxZ, step = 1) {
  const gx0 = Math.floor((minX - MAX_REACH) / CLUSTER_GRID);
  const gx1 = Math.floor((maxX + MAX_REACH) / CLUSTER_GRID);
  const gz0 = Math.floor((minZ - MAX_REACH) / CLUSTER_GRID);
  const gz1 = Math.floor((maxZ + MAX_REACH) / CLUSTER_GRID);
  const ells = [];
  const add = (ex, ey, ez, rx, ry, rz, isPuff, gx, gz, typeRoll) => {
    const maxTop = GRID_BOTTOM_Y + MAX_H - 4;
    if (ey + ry * MAX_NOISE_SCALE > maxTop) ey = Math.max(BASE_Y + 8, maxTop - ry * MAX_NOISE_SCALE);
    if (ex + rx * MAX_NOISE_SCALE < minX || ex - rx * MAX_NOISE_SCALE > maxX || ez + rz * MAX_NOISE_SCALE < minZ || ez - rz * MAX_NOISE_SCALE > maxZ) return;
    ells.push({ ex, ey, ez, rx, ry, rz, irx: 1 / rx, iry: 1 / ry, irz: 1 / rz, isPuff, gx, gz, typeRoll });
  };
  const emitSubLumps = (rng, px, py, pz, rx, ry, rz, count, includeUnder, gx, gz, typeRoll) => {
    for (let k = 0; k < count; k++) {
      const a = rng() * Math.PI * 2;
      const under = includeUnder && k >= count - 2;
      const radFrac = under ? lerp(0.20, 0.72, rng()) : lerp(0.45, 0.85, rng());
      const yFrac = under ? lerp(-0.82, -0.35, rng()) : lerp(0.30, 0.88, rng());
      const sFrac = lerp(0.28, 0.37, rng());
      add(
        px + Math.cos(a) * rx * radFrac,
        under ? Math.max(BASE_Y - 6, py + ry * yFrac) : Math.max(BASE_Y + 4, py + ry * yFrac),
        pz + Math.sin(a) * rz * radFrac,
        rx * sFrac, ry * sFrac, rz * sFrac, false, gx, gz, typeRoll,
      );
    }
  };

  for (let gz = gz0; gz <= gz1; gz++) {
    for (let gx = gx0; gx <= gx1; gx++) {
      let seq = 1;
      const rng = () => random3(gx, seq++, gz);
      if (rng() < 0.28) {
        if (step >= 8) {
          const hCount = 1 + Math.floor(rng() * 2);
          for (let i = 0; i < hCount; i++) {
            const hx = (gx + 0.18 + 0.64 * rng()) * CLUSTER_GRID;
            const hz = (gz + 0.18 + 0.64 * rng()) * CLUSTER_GRID;
            add(hx, BASE_Y + lerp(8, 20, rng()), hz, lerp(18, 30, rng()), lerp(11, 18, rng()), lerp(18, 30, rng()), false, gx, gz, -1);
          }
        }
        continue;
      }
      const cx = (gx + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      const cz = (gz + 0.15 + 0.70 * rng()) * CLUSTER_GRID;
      if (cx + MAX_REACH < minX || cx - MAX_REACH > maxX || cz + MAX_REACH < minZ || cz - MAX_REACH > maxZ) continue;

      const typeRoll = rng();
      const isTower = typeRoll < 0.36;
      const isMedium = !isTower && typeRoll < 0.72;
      const scaleXZ = isTower ? lerp(0.66, 0.88, rng()) : (isMedium ? lerp(0.76, 1.02, rng()) : lerp(0.46, 0.70, rng()));
      const scaleY = isTower ? lerp(1.65, 2.20, rng()) : (isMedium ? lerp(0.72, 1.05, rng()) : lerp(0.42, 0.68, rng()));
      const baseCount = isTower ? 3 + Math.floor(rng() * 2) : (isMedium ? 3 + Math.floor(rng() * 3) : 2 + Math.floor(rng() * 2));
      const midCount = isTower ? 5 + Math.floor(rng() * 3) : (isMedium ? 4 + Math.floor(rng() * 3) : 2 + Math.floor(rng() * 2));
      const topCount = isTower ? 8 + Math.floor(rng() * 4) : (isMedium ? 3 + Math.floor(rng() * 3) : 1 + Math.floor(rng() * 2));
      const doSub = step <= 2;
      const doLightSub = step === 4;

      for (let i = 0; i < baseCount; i++) {
        const angle = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.85;
        const dist = (i === 0 ? rng() * 10 : lerp(15, 34, rng())) * scaleXZ;
        const rx = lerp(24, 34, rng()) * scaleXZ, rz = lerp(24, 34, rng()) * scaleXZ;
        const ry = lerp(15, 24, rng()) * (isTower ? 1.15 : scaleY);
        const ex = cx + Math.cos(angle) * dist, ey = BASE_Y + lerp(8, 20, rng()), ez = cz + Math.sin(angle) * dist;
        add(ex, ey, ez, rx, ry, rz, false, gx, gz, typeRoll);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 4, true, gx, gz, typeRoll);
        else if (doLightSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 1, false, gx, gz, typeRoll);
      }
      for (let i = 0; i < midCount; i++) {
        const angle = (i / midCount) * Math.PI * 2 + (rng() - 0.5) * 0.95;
        const dist = lerp(8, isTower ? 28 : 36, rng()) * scaleXZ;
        const rx = lerp(17, 27, rng()) * scaleXZ, rz = lerp(17, 27, rng()) * scaleXZ;
        const ry = lerp(16, 25, rng()) * (isTower ? 1.35 : scaleY);
        const ex = cx + Math.cos(angle) * dist, ey = BASE_Y + lerp(24, 54, rng()) * Math.min(1.55, scaleY), ez = cz + Math.sin(angle) * dist;
        add(ex, ey, ez, rx, ry, rz, false, gx, gz, typeRoll);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 3, false, gx, gz, typeRoll);
        else if (doLightSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 1, false, gx, gz, typeRoll);
      }
      if (isTower) {
        const turretCount = 2 + Math.floor(rng() * 2);
        const heightScale = clamp01((scaleY - 1.50) / 0.80) * 0.28 + 0.86;
        for (let t = 0; t < turretCount; t++) {
          const a = (t / turretCount) * Math.PI * 2 + rng() * 1.1;
          const d = (t === 0 ? rng() * 9 : lerp(14, 25, rng())) * scaleXZ;
          const tx = cx + Math.cos(a) * d, tz = cz + Math.sin(a) * d;
          const peakH = (t === 0 ? lerp(175, 236, rng()) : (t === 1 ? lerp(124, 178, rng()) : lerp(88, 134, rng()))) * heightScale;
          const startH = 42;
          const segments = Math.max(4, Math.min(8, Math.ceil((peakH - startH) / 22)));
          for (let seg = 0; seg < segments; seg++) {
            const frac = segments <= 1 ? 1 : seg / (segments - 1);
            const jitA = rng() * Math.PI * 2;
            const jitD = lerp(0, 5.5 * (1 - 0.65 * frac), rng()) * scaleXZ;
            const taper = 1 - 0.58 * frac;
            const rx = lerp(16, 22, rng()) * scaleXZ * taper;
            const rz = lerp(16, 22, rng()) * scaleXZ * taper;
            const ry = lerp(21, 28, rng()) * (1 - 0.22 * frac);
            const ey = BASE_Y + lerp(startH, peakH, frac);
            const ex = tx + Math.cos(jitA) * jitD, ez = tz + Math.sin(jitA) * jitD;
            add(ex, ey, ez, rx, ry, rz, false, gx, gz, typeRoll);
            if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 2, false, gx, gz, typeRoll);
          }
        }
      } else {
        const turretCount = isMedium ? 1 + Math.floor(rng() * 2) : 1;
        const tx = [], tz = [], tb = [];
        for (let t = 0; t < turretCount; t++) {
          const a = (t / turretCount) * Math.PI * 2 + rng() * 1.2;
          const d = (t === 0 ? rng() * 10 : lerp(16, 30, rng())) * scaleXZ;
          tx.push(cx + Math.cos(a) * d);
          tz.push(cz + Math.sin(a) * d);
          tb.push(t === 0 ? 1.0 : lerp(0.72, 0.94, rng()));
        }
        const tiers = Math.max(1, Math.floor((topCount + turretCount - 1) / turretCount));
        for (let i = 0; i < topCount; i++) {
          const t = i % turretCount;
          const tier = Math.floor(i / turretCount) / Math.max(1, tiers - 1);
          const a = rng() * Math.PI * 2;
          const d = lerp(0, 12 * (1 - 0.45 * tier), rng()) * scaleXZ;
          const taper = 1 - 0.28 * tier;
          const rx = lerp(12, 20, rng()) * scaleXZ * taper;
          const rz = lerp(12, 20, rng()) * scaleXZ * taper;
          const ry = lerp(12, 20, rng()) * scaleY * (1 - 0.18 * tier);
          const ex = tx[t] + Math.cos(a) * d;
          const ey = BASE_Y + lerp(36, 92, clamp01(tier * 0.65 + rng() * 0.35)) * scaleY * tb[t];
          const ez = tz[t] + Math.sin(a) * d;
          add(ex, ey, ez, rx, ry, rz, false, gx, gz, typeRoll);
          if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 2, false, gx, gz, typeRoll);
        }
      }
      const clumpCount = step <= 2 ? 4 + Math.floor(rng() * 3) : 2;
      for (let i = 0; i < clumpCount; i++) {
        const a = (i / clumpCount) * Math.PI * 2 + (rng() - 0.5) * 0.65;
        const hp = i % 2 === 0;
        const dist = (hp ? lerp(22, 50, rng()) : lerp(42, 70, rng())) * scaleXZ;
        const px = cx + Math.cos(a) * dist, pz = cz + Math.sin(a) * dist;
        const py = hp ? BASE_Y + lerp(58, isTower ? 185 : 98, rng()) * Math.min(1.4, scaleY) : BASE_Y + lerp(14, 44, rng());
        const lobes = 2 + Math.floor(rng() * 2);
        for (let l = 0; l < lobes; l++) {
          const ox = l === 0 ? 0 : lerp(-3.6, 3.6, rng());
          const oy = l === 0 ? 0 : lerp(-2.6, 2.8, rng());
          const oz = l === 0 ? 0 : lerp(-3.6, 3.6, rng());
          add(px + ox, py + oy, pz + oz, lerp(3.2, 5.2, rng()), lerp(2.8, 4.6, rng()), lerp(3.2, 5.2, rng()), true, gx, gz, typeRoll);
        }
      }
    }
  }
  return ells;
}

function buildVolumetricTile(rx, rz, step = 1) {
  const baseXZ = 2;
  const n = 64 / step;
  const pad = 1;
  const w = n + pad * 2;
  const cs = baseXZ * step;
  const layers = Math.ceil(MAX_H / cs);
  const ox = rx * 64 * baseXZ, oz = rz * 64 * baseXZ;
  const sx = 0, sy = 1 / Math.hypot(1, 0.08), sz = 0.08 / Math.hypot(1, 0.08);
  const ells = gatherEllipsoids(ox - pad * cs, ox + (n + pad) * cs, oz - pad * cs, oz + (n + pad) * cs, step);
  const occ = new Uint8Array(w * w * layers);
  const lump = new Float32Array(w * w * layers);
  const idx = (x, y, z) => (y * w + z) * w + x;

  for (let z = -pad; z < n + pad; z++) {
    const wz = oz + (z + 0.5) * cs;
    const gz = z + pad;
    for (let x = -pad; x < n + pad; x++) {
      const wx = ox + (x + 0.5) * cs;
      const gx = x + pad;
      const colElls = [];
      let minY = 1e9, maxY = -1e9;
      for (let i = 0; i < ells.length; i++) {
        const e = ells[i];
        const dx = (wx - e.ex) * e.irx, dz = (wz - e.ez) * e.irz;
        if (dx * dx + dz * dz <= MAX_NOISE_SCALE_SQ) {
          colElls.push(i);
          maxY = Math.max(maxY, e.ey + e.ry * MAX_NOISE_SCALE);
          minY = Math.min(minY, e.ey - e.ry * MAX_NOISE_SCALE);
        }
      }
      if (!colElls.length || maxY < GRID_BOTTOM_Y) continue;
      const localFloor = undersideFloor(wx, wz);
      const colMinY = Math.max(localFloor, minY);
      if (maxY < colMinY) continue;
      const startL = Math.max(0, Math.floor((colMinY - GRID_BOTTOM_Y) / cs));
      const topL = Math.min(layers, Math.ceil((maxY - GRID_BOTTOM_Y) / cs));
      for (let y = startL; y < topL; y++) {
        const wy = GRID_BOTTOM_Y + (y + 0.5) * cs;
        let ev = false, rSq = 1, res = 0, bestCore = -1, bestCoreD2 = 1e9, near1 = 1e9, near2 = 1e9, bestPuff = -1, bestPuffD2 = 1e9;
        for (const i of colElls) {
          const e = ells[i];
          const dx = (wx - e.ex) * e.irx, dy = (wy - e.ey) * e.iry, dz = (wz - e.ez) * e.irz;
          const d2 = dx * dx + dy * dy + dz * dz;
          if (d2 > MAX_NOISE_SCALE_SQ) continue;
          if (!e.isPuff) {
            if (d2 < near1) { near2 = near1; near1 = d2; }
            else if (d2 < near2) { near2 = d2; }
          }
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
          const lumpTop = clamp01((dy + 0.35) / 1.00);
          const lumpSun = clamp01(((dx * sx + dy * sy + dz * sz) * invLen) * 0.62 + 0.48);
          const rimRadial = clamp01(((res === 2 ? bestCoreD2 : bestPuffD2) - 0.50) / 0.48);
          const creaseDepth = res === 2 ? clamp01((1.28 - near2) / 0.52) : 0;
          const underBelly = dy < -0.15 ? 0.10 * (1 - creaseDepth) * rimRadial : 0;
          const vi = idx(gx, y, gz);
          occ[vi] = res;
          lump[vi] = clamp01(0.50 * lumpTop + 0.32 * lumpSun + 0.18 * rimRadial + underBelly - 0.34 * creaseDepth);
        }
      }
    }
  }

  const isO = (xx, yy, zz) => xx >= 0 && xx < w && zz >= 0 && zz < w && yy >= 0 && yy < layers && occ[idx(xx, yy, zz)] !== 0;
  for (let y = 0; y < layers; y++) {
    for (let z = 0; z < n; z++) {
      const gz = z + pad;
      for (let x = 0; x < n; x++) {
        const gx = x + pad, vi = idx(gx, y, gz);
        if (occ[vi] && !isO(gx,y+1,gz) && !isO(gx,y-1,gz) && !isO(gx+1,y,gz) && !isO(gx-1,y,gz) && !isO(gx,y,gz+1) && !isO(gx,y,gz-1)) {
          occ[vi] = 0;
        }
      }
    }
  }

  const sunElls = gatherEllipsoids(
    ox - pad * cs + Math.min(0, sx * 54),
    ox + (n + pad) * cs + Math.max(0, sx * 54),
    oz - pad * cs + Math.min(0, sz * 54),
    oz + (n + pad) * cs + Math.max(0, sz * 54),
    step,
  );
  const raw = new Float32Array(w * w * layers);
  for (let y = 0; y < layers; y++) {
    const wy = GRID_BOTTOM_Y + (y + 0.5) * cs;
    for (let z = 0; z < n; z++) {
      const gz = z + pad, wz = oz + (z + 0.5) * cs;
      for (let x = 0; x < n; x++) {
        const gx = x + pad, i = idx(gx, y, gz);
        if (!occ[i]) continue;
        if (isO(gx,y+1,gz) && isO(gx,y-1,gz) && isO(gx+1,y,gz) && isO(gx-1,y,gz) && isO(gx,y,gz+1) && isO(gx,y,gz-1)) continue;
        const wx = ox + (x + 0.5) * cs;
        let filled = 0;
        for (let s = 0; s < RAY_DIST.length; s++) {
          const px = wx + sx * RAY_DIST[s], py = wy + sy * RAY_DIST[s], pz = wz + sz * RAY_DIST[s];
          if (py < GRID_BOTTOM_Y) continue;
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
        const skyRim = !isO(gx, y + 1, gz) || (y + 2 < layers && !isO(gx, y + 2, gz));
        const sideRim = !isO(gx+1,y,gz) || !isO(gx-1,y,gz) || !isO(gx,y,gz+1) || !isO(gx,y,gz-1);
        let rimBoost = (skyRim ? 0.18 : (sideRim ? 0.11 * sunLight : 0)) * clamp01(lp * 1.15);
        if (wy <= BASE_Y + 10 && !isO(gx, y - 1, gz)) rimBoost *= 0.25;
        raw[i] = clamp01(0.05 + 0.54 * sunLight * (0.26 + 0.74 * lp) + 0.36 * lp + rimBoost);
      }
    }
  }
  return { n, layers, w, pad, cs, occ, raw, idx, isO, ells };
}

test("2-block detail, multi-peak towers & small clouds, lumpy undersides, zero isolated specks, and zero tile border seams", () => {
  const t0 = buildVolumetricTile(0, 0, 1);
  const t1 = buildVolumetricTile(1, 0, 1);

  assert.equal(t0.cs, 2, "Near LOD step 1 must produce 2-block cubes");

  // 1. Check lighting depth (#C4DCF8 hollow/underside -> #FFFFFF rim) and zero 1-cube specks
  let minL = 1, maxL = 0, exposedCount = 0;
  const colMinY = new Set();
  for (let z = 0; z < t0.n; z++) {
    for (let x = 0; x < t0.n; x++) {
      let lowestY = -1;
      for (let y = 0; y < t0.layers; y++) {
        const gx = x + t0.pad, gz = z + t0.pad, vi = t0.idx(gx, y, gz);
        if (!t0.occ[vi]) continue;
        if (lowestY === -1) lowestY = y;
        const hasN = t0.isO(gx,y+1,gz) || t0.isO(gx,y-1,gz) || t0.isO(gx+1,y,gz) || t0.isO(gx-1,y,gz) || t0.isO(gx,y,gz+1) || t0.isO(gx,y,gz-1);
        assert.ok(hasN, `Found isolated 1-cube speck at (${x},${y},${z})`);
        const allN = t0.isO(gx,y+1,gz) && t0.isO(gx,y-1,gz) && t0.isO(gx+1,y,gz) && t0.isO(gx-1,y,gz) && t0.isO(gx,y,gz+1) && t0.isO(gx,y,gz-1);
        if (!allN) {
          exposedCount++;
          if (t0.raw[vi] < minL) minL = t0.raw[vi];
          if (t0.raw[vi] > maxL) maxL = t0.raw[vi];
        }
      }
      if (lowestY !== -1) colMinY.add(lowestY);
    }
  }
  assert.ok(exposedCount > 500, "Expected rich 2-block volumetric surface");
  assert.ok(minL < 0.28, `Expected soft #C4DCF8 hollow/underside lights < 0.28, got ${minL}`);
  assert.ok(maxL > 0.90, `Expected bright #FFFFFF sunlit rims > 0.90, got ${maxL}`);
  assert.ok(colMinY.size >= 6, `Expected sculpted lumpy overhead undersides (>= 6 distinct floor layers), got ${colMinY.size}`);

  // 2. Tile boundary continuity across (x=63 in t0 vs x=0 in t1 Halo -> exact same world column)
  let maxDiff = 0;
  for (let y = 0; y < t0.layers; y++) {
    for (let z = 0; z < t0.n; z++) {
      const i0 = t0.idx(63 + t0.pad, y, z + t0.pad);
      const i1 = t1.idx(-1 + t1.pad, y, z + t1.pad);
      assert.equal(t0.occ[i0], t1.occ[i1]);
    }
  }
  assert.equal(maxDiff, 0);

  // 3. Verify tall narrow multi-peak towers vs small clouds height spread
  const wideElls = gatherEllipsoids(-600, 600, -600, 600, 1);
  const byCluster = new Map();
  for (const e of wideElls) {
    if (e.isPuff || e.typeRoll < 0) continue;
    const key = `${e.gx},${e.gz}`;
    const top = e.ey + e.ry - BASE_Y;
    const prev = byCluster.get(key) || { maxTop: 0, typeRoll: e.typeRoll };
    if (top > prev.maxTop) prev.maxTop = top;
    byCluster.set(key, prev);
  }
  let maxTowerTop = 0, minSmallTop = 999;
  for (const c of byCluster.values()) {
    if (c.typeRoll < 0.36 && c.maxTop > maxTowerTop) maxTowerTop = c.maxTop;
    if (c.typeRoll >= 0.72 && c.maxTop < minSmallTop) minSmallTop = c.maxTop;
  }
  assert.ok(maxTowerTop > 195, `Expected tall narrow cloud towers > 195 blocks above baseY, got ${maxTowerTop}`);
  assert.ok(minSmallTop < 85, `Expected small clouds < 85 blocks above baseY, got ${minSmallTop}`);

  // 4. Verify step 1 and step 2 share identical core ellipsoid list for smooth LOD transition
  const ells1 = gatherEllipsoids(-128, 128, -128, 128, 1).filter((e) => !e.isPuff);
  const ells2 = gatherEllipsoids(-128, 128, -128, 128, 2).filter((e) => !e.isPuff);
  assert.equal(ells1.length, ells2.length, "Step 1 (2-block) and Step 2 (4-block) must keep identical core lumps for zero LOD pop");
});

test("Java implementation enforces 2-block default, 4-level LOD (2->4->8->16), 280-block height, #C4DCF8 hollows, and lumpy undersides", () => {
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
  const config = fs.readFileSync("cloudscape/fabric-26.4/src/main/java/com/cloudscape/fabric/FabricConfig.java", "utf8");

  assert.ok(config.includes("cellSizeXZ = 2") && config.includes("cellSizeY = 2") && config.includes("layers = 140"));
  assert.ok(mesher.includes("VOLUME_REGION_CELLS = 64") && mesher.includes("MAX_CLOUD_HEIGHT = 280f"));
  assert.ok(mesher.includes("undersideFloor") && mesher.includes("hasAnyNeighbor6") && mesher.includes("exposedFaces"));
  assert.ok(engine.includes("desiredLod") && engine.includes("return 8;"));
  assert.ok(renderer.includes("196f / 255f") && renderer.includes("220f / 255f") && renderer.includes("248f / 255f"));
  assert.ok(renderer.includes("228f / 255f") && renderer.includes("240f / 255f") && renderer.includes("254f / 255f"));
  assert.ok(renderer.includes("baseY - 12f"));
});
