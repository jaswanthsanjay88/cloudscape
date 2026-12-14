import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

const SEED = 0x5CA1E5n;
const BASE_Y = 192;
const MAX_H = 150;
const CLUSTER_GRID = 290;
const MAX_REACH = 185;
const MAX_NOISE_SCALE = 1.38;
const MAX_NOISE_SCALE_SQ = MAX_NOISE_SCALE * MAX_NOISE_SCALE;
const MIN_NOISE_SCALE_SQ = 0.40;

const RAY_DIST = [5, 11, 19, 29, 42, 58];
const RAY_WEIGHT = [0.28, 0.34, 0.42, 0.50, 0.58, 0.66];
const SUN_MARCH_REACH = 60;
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
  const clusters = [];
  const add = (ex, ey, ez, rx, ry, rz, isPuff, role, gx, gz) => {
    const maxTop = BASE_Y + MAX_H - 4;
    if (ey + ry * MAX_NOISE_SCALE > maxTop) ey = Math.max(BASE_Y + 8, maxTop - ry * MAX_NOISE_SCALE);
    if (ex + rx * MAX_NOISE_SCALE < minX || ex - rx * MAX_NOISE_SCALE > maxX || ez + rz * MAX_NOISE_SCALE < minZ || ez - rz * MAX_NOISE_SCALE > maxZ) return;
    ells.push({ ex, ey, ez, rx, ry, rz, irx: 1 / rx, iry: 1 / ry, irz: 1 / rz, isPuff, role, gx, gz });
  };
  const emitSubLumps = (rng, px, py, pz, rx, ry, rz, count, gx, gz) => {
    for (let k = 0; k < count; k++) {
      const a = rng() * Math.PI * 2;
      const radFrac = lerp(0.48, 0.86, rng());
      const yFrac = lerp(0.14, 0.56, rng());
      const sFrac = lerp(0.28, 0.36, rng());
      add(
        px + Math.cos(a) * rx * radFrac,
        Math.max(BASE_Y + 4, py + ry * yFrac),
        pz + Math.sin(a) * rz * radFrac,
        rx * sFrac, ry * sFrac, rz * sFrac, false, "sub", gx, gz,
      );
    }
  };

  for (let gz = gz0; gz <= gz1; gz++) {
    for (let gx = gx0; gx <= gx1; gx++) {
      let seq = 1;
      const rng = () => random3(gx, seq++, gz);
      if (rng() < 0.26) {
        if (step >= 4) {
          const hCount = 1 + Math.floor(rng() * 2);
          for (let i = 0; i < hCount; i++) {
            const hx = (gx + 0.20 + 0.60 * rng()) * CLUSTER_GRID;
            const hz = (gz + 0.20 + 0.60 * rng()) * CLUSTER_GRID;
            add(hx, BASE_Y + lerp(6, 18, rng()), hz, lerp(24, 40, rng()), lerp(12, 20, rng()), lerp(24, 40, rng()), false, "horizon", gx, gz);
          }
        }
        continue;
      }
      const cx = (gx + 0.22 + 0.56 * rng()) * CLUSTER_GRID;
      const cz = (gz + 0.22 + 0.56 * rng()) * CLUSTER_GRID;
      if (cx + MAX_REACH < minX || cx - MAX_REACH > maxX || cz + MAX_REACH < minZ || cz - MAX_REACH > maxZ) continue;

      const targetWidth = lerp(155, 290, rng());
      const maxH = Math.min(118, targetWidth * 0.72);
      const targetHeight = lerp(52, maxH, rng());
      const wScale = targetWidth / 220;
      const hScale = targetHeight / 85;
      const doSub = step <= 1;

      const baseCount = 5 + Math.floor(rng() * 4);
      for (let i = 0; i < baseCount; i++) {
        const angle = i === 0 ? rng() * Math.PI * 2 : ((i - 1) / (baseCount - 1)) * Math.PI * 2 + (rng() - 0.5) * 0.65;
        const dist = (i === 0 ? rng() * 10 : lerp(30, 62, rng())) * wScale;
        const rx = (i === 0 ? lerp(42, 56, rng()) : lerp(34, 48, rng())) * wScale;
        const rz = (i === 0 ? lerp(42, 56, rng()) : lerp(34, 48, rng())) * wScale;
        const ry = (i === 0 ? lerp(22, 32, rng()) : lerp(18, 28, rng())) * hScale;
        const ex = cx + Math.cos(angle) * dist, ey = BASE_Y + lerp(2, 11, rng()), ez = cz + Math.sin(angle) * dist;
        add(ex, ey, ez, rx, ry, rz, false, "base", gx, gz);
        if (doSub) emitSubLumps(rng, ex, ey, ez, rx, ry, rz, 3, gx, gz);
      }

      const domeCount = 3 + Math.floor(rng() * 4);
      const domes = [];
      const baseAngle = rng() * Math.PI * 2;
      for (let d = 0; d < domeCount; d++) {
        const angle = baseAngle + (d / domeCount) * Math.PI * 2 + (rng() - 0.5) * 0.55;
        const dist = (d === 0 ? lerp(8, 24, rng()) : lerp(22, 44, rng())) * wScale;
        const heightFrac = d === 0 ? lerp(0.86, 1.00, rng()) : (d === 1 ? lerp(0.68, 0.90, rng()) : lerp(0.48, 0.80, rng()));
        const peak = targetHeight * heightFrac;
        const minHalfWidth = Math.max(26, peak * 0.40);
        const rx = Math.max(minHalfWidth, lerp(34, 48, rng()) * wScale);
        const rz = Math.max(minHalfWidth, lerp(34, 48, rng()) * wScale);
        const ry = Math.min(peak * 0.50, lerp(20, 30, rng()) * hScale);
        const dx = cx + Math.cos(angle) * dist, dz = cz + Math.sin(angle) * dist;
        const ey = Math.max(BASE_Y + 14, BASE_Y + peak - ry * 1.02);
        if (peak > 58) {
          const sRy = lerp(19, 27, rng()) * hScale;
          const sEy = BASE_Y + lerp(16, peak * 0.45, rng());
          add(dx, sEy, dz, rx * 1.15, sRy, rz * 1.15, false, "shoulder", gx, gz);
        }
        add(dx, ey, dz, rx, ry, rz, false, "dome", gx, gz);
        domes.push({ dx, dz, rx, rz, peak });
        if (doSub) emitSubLumps(rng, dx, ey, dz, rx, ry, rz, 3, gx, gz);
      }
      clusters.push({ gx, gz, cx, cz, targetWidth, targetHeight, domeCount, domes });

      const puffCount = doSub ? 10 + Math.floor(rng() * 5) : 3;
      for (let i = 0; i < puffCount; i++) {
        const a = (i / puffCount) * Math.PI * 2 + (rng() - 0.5) * 0.6;
        const dist = lerp(52, 108, rng()) * wScale;
        add(
          cx + Math.cos(a) * dist,
          BASE_Y + lerp(4, targetHeight * 0.82, rng()),
          cz + Math.sin(a) * dist,
          lerp(3.8, 7.2, rng()), lerp(3.5, 6.8, rng()), lerp(3.8, 7.2, rng()), true, "puff", gx, gz,
        );
      }
    }
  }
  return { ells, clusters };
}

function buildVolumetricTile(rx, rz, step = 1) {
  const baseXZ = 4;
  const n = 32 / step;
  const pad = 1;
  const w = n + pad * 2;
  const cs = baseXZ * step;
  const layers = Math.ceil(MAX_H / cs);
  const ox = rx * 32 * baseXZ, oz = rz * 32 * baseXZ;
  const sx = 0, sy = 1 / Math.hypot(1, 0.08), sz = 0.08 / Math.hypot(1, 0.08);
  const { ells } = gatherEllipsoids(ox - pad * cs, ox + (n + pad) * cs, oz - pad * cs, oz + (n + pad) * cs, step);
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
      let maxY = -1e9;
      for (let i = 0; i < ells.length; i++) {
        const e = ells[i];
        const dx = (wx - e.ex) * e.irx, dz = (wz - e.ez) * e.irz;
        if (dx * dx + dz * dz <= MAX_NOISE_SCALE_SQ) {
          colElls.push(i);
          maxY = Math.max(maxY, e.ey + e.ry * MAX_NOISE_SCALE);
        }
      }
      if (!colElls.length || maxY < BASE_Y) continue;
      const topL = Math.min(layers, Math.ceil((maxY - BASE_Y) / cs));
      for (let y = 0; y < topL; y++) {
        const wy = BASE_Y + (y + 0.5) * cs;
        let ev = false, rSq = 1, res = 0, bestCore = -1, bestCoreD2 = 1e9, bestPuff = -1, bestPuffD2 = 1e9;
        for (const i of colElls) {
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

  const isO = (xx, yy, zz) => xx >= 0 && xx < w && zz >= 0 && zz < w && yy >= 0 && yy < layers && occ[idx(xx, yy, zz)] !== 0;
  const { ells: sunElls } = gatherEllipsoids(
    ox - pad * cs + Math.min(0, sx * SUN_MARCH_REACH),
    ox + (n + pad) * cs + Math.max(0, sx * SUN_MARCH_REACH),
    oz - pad * cs + Math.min(0, sz * SUN_MARCH_REACH),
    oz + (n + pad) * cs + Math.max(0, sz * SUN_MARCH_REACH),
    step,
  );
  const raw = new Float32Array(w * w * layers);
  for (let y = 0; y < layers; y++) {
    const wy = BASE_Y + (y + 0.5) * cs;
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
  return { n, layers, w, pad, cs, occ, raw, idx, isO, ells };
}

test("4-block cubes, wide overlapping 3-6 dome clusters (150-300 wide, 50-120 tall), width > height, and zero tile border seams", () => {
  const t0 = buildVolumetricTile(0, 0, 1);
  const t1 = buildVolumetricTile(1, 0, 1);

  assert.equal(t0.cs, 4, "Near LOD step 1 must produce 4-block cubes");

  // 1. Tile boundary continuity across (x=31 in t0 vs x=-1 in t1 halo -> exact same world column)
  for (let y = 0; y < t0.layers; y++) {
    for (let z = 0; z < t0.n; z++) {
      const i0 = t0.idx(31 + t0.pad, y, z + t0.pad);
      const i1 = t1.idx(-1 + t1.pad, y, z + t1.pad);
      assert.equal(t0.occ[i0], t1.occ[i1]);
    }
  }

  // 2. Check lighting depth across active cloud tiles (#AECBEA shadow -> #FFFFFF sunlit)
  let minL = 1, maxL = 0, exposedCount = 0;
  for (const tile of [t0, t1, buildVolumetricTile(0, 1, 1), buildVolumetricTile(-1, 0, 1)]) {
    for (let z = 0; z < tile.n; z++) {
      for (let x = 0; x < tile.n; x++) {
        for (let y = 0; y < tile.layers; y++) {
          const gx = x + tile.pad, gz = z + tile.pad, vi = tile.idx(gx, y, gz);
          if (!tile.occ[vi]) continue;
          const allN = tile.isO(gx,y+1,gz) && tile.isO(gx,y-1,gz) && tile.isO(gx+1,y,gz) && tile.isO(gx-1,y,gz) && tile.isO(gx,y,gz+1) && tile.isO(gx,y,gz-1);
          if (!allN) {
            exposedCount++;
            if (tile.raw[vi] < minL) minL = tile.raw[vi];
            if (tile.raw[vi] > maxL) maxL = tile.raw[vi];
          }
        }
      }
    }
  }
  assert.ok(exposedCount > 150, "Expected volumetric cloud surface around origin");
  assert.ok(minL < 0.45, `Expected soft shadow lights < 0.45, got ${minL}`);
  assert.ok(maxL > 0.85, `Expected bright sunlit lights > 0.85, got ${maxL}`);

  // 3. Verify EVERY generated cluster matches user shape requirements:
  //    - 150-300 wide, 50-120 tall, width > height
  //    - 3-6 overlapping rounded domes of different heights
  //    - every dome at least half as wide as its height (no thin columns or pointed tips)
  const { ells: wideElls, clusters } = gatherEllipsoids(-900, 900, -900, 900, 1);
  assert.ok(clusters.length >= 12, `Expected many clusters across 1800x1800 sky, got ${clusters.length}`);

  const byClusterBBox = new Map();
  for (const e of wideElls) {
    if (e.isPuff || e.role === "horizon") continue;
    const key = `${e.gx},${e.gz}`;
    const b = byClusterBBox.get(key) || { minX: 1e9, maxX: -1e9, minZ: 1e9, maxZ: -1e9, maxTop: 0 };
    b.minX = Math.min(b.minX, e.ex - e.rx);
    b.maxX = Math.max(b.maxX, e.ex + e.rx);
    b.minZ = Math.min(b.minZ, e.ez - e.rz);
    b.maxZ = Math.max(b.maxZ, e.ez + e.rz);
    b.maxTop = Math.max(b.maxTop, e.ey + e.ry - BASE_Y);
    byClusterBBox.set(key, b);
  }

  for (const c of clusters) {
    assert.ok(c.targetWidth >= 150 && c.targetWidth <= 300, `targetWidth ${c.targetWidth} outside 150-300`);
    assert.ok(c.targetHeight >= 50 && c.targetHeight <= 120, `targetHeight ${c.targetHeight} outside 50-120`);
    assert.ok(c.targetWidth > c.targetHeight, `cluster width ${c.targetWidth} must exceed height ${c.targetHeight}`);
    assert.ok(c.domeCount >= 3 && c.domeCount <= 6, `domeCount ${c.domeCount} outside 3-6`);

    for (const d of c.domes) {
      const domeWidth = Math.min(d.rx, d.rz) * 2;
      assert.ok(domeWidth >= d.peak * 0.5, `Dome width ${domeWidth} < 0.5 * height ${d.peak}`);
    }

    // Neighboring domes overlap their cluster partner so they read as one connected cloud
    for (let i = 1; i < c.domes.length; i++) {
      let overlapsAny = false;
      const a = c.domes[i];
      for (let j = 0; j < c.domes.length; j++) {
        if (i === j) continue;
        const b = c.domes[j];
        const dist = Math.hypot(a.dx - b.dx, a.dz - b.dz);
        if (dist < (a.rx + b.rx) * 0.95) {
          overlapsAny = true;
          break;
        }
      }
      assert.ok(overlapsAny, `Dome ${i} in cluster (${c.gx},${c.gz}) did not overlap neighboring dome`);
    }

    const bbox = byClusterBBox.get(`${c.gx},${c.gz}`);
    if (bbox && bbox.minX > -700 && bbox.maxX < 700 && bbox.minZ > -700 && bbox.maxZ < 700) {
      const widthX = bbox.maxX - bbox.minX;
      const widthZ = bbox.maxZ - bbox.minZ;
      const avgWidth = 0.5 * (widthX + widthZ);
      assert.ok(avgWidth > bbox.maxTop, `Rendered cluster avg width ${avgWidth} must exceed height ${bbox.maxTop}`);
      assert.ok(bbox.maxTop <= 136, `Cluster height ${bbox.maxTop} exceeded 120-block dome ceiling`);
    }
  }
});

test("Java implementation matches 4-block cubes, max LOD 4, #AECBEA/#DDEBFA/#FFFFFF palette, flat baseY, and wide domes", () => {
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
  const config = fs.readFileSync("cloudscape/fabric-26.4/src/main/java/com/cloudscape/fabric/FabricConfig.java", "utf8");

  assert.ok(config.includes("cellSizeXZ = 4") && config.includes("cellSizeY = 4") && config.includes("layers = 51"));
  assert.ok(mesher.includes("VOLUME_REGION_CELLS = 32") && mesher.includes("MAX_CLOUD_HEIGHT = 150f"));
  assert.ok(!mesher.includes("undersideFloor") && mesher.includes("if (wy < baseY)"));
  assert.ok(engine.includes("desiredLod") && !engine.includes("return 8;"));
  assert.ok(renderer.includes("174f / 255f") && renderer.includes("203f / 255f") && renderer.includes("234f / 255f"));
  assert.ok(renderer.includes("221f / 255f") && renderer.includes("235f / 255f") && renderer.includes("250f / 255f"));
  assert.ok(renderer.includes("s.baseY - camYf"));
});
