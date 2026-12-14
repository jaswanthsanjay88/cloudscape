import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import { execFileSync } from "node:child_process";

const CELL = 4;
const GRID = 320;
const BASE_Y = 192;
const NY = 60;
const MAX_H = NY * CELL;
const SEED = 1234;
const SUN_STEP_BLOCKS = 8;
const SUN_STEPS = 8;
const AO_OFFSET_BLOCKS = 8;

// Exact Java int-overflow + >>> hashes matching CloudMesher.java
function h01(i, j, k) {
  let x = (Math.imul(i | 0, 374761393) + Math.imul(j | 0, 668265263) + Math.imul(k | 0, 1274126177) + Math.imul(SEED, 1103515245)) | 0;
  x = Math.imul(x ^ (x >>> 13), 1274126177);
  return ((x ^ (x >>> 16)) & 0xFFFFFF) / 16777216.0;
}

function rnoise(a, b, c) {
  let n = (Math.imul(a | 0, 374761393) + Math.imul(b | 0, 668265263) + Math.imul(c | 0, 1442695041) + (SEED | 0)) | 0;
  n = Math.imul(n ^ (n >>> 13), 1274126177);
  return ((n ^ (n >>> 16)) & 0xFFFF) / 65535.0;
}

function vnoise(x, y, z) {
  const xi = Math.floor(x);
  const yi = Math.floor(y);
  const zi = Math.floor(z);
  const fx = x - xi;
  const fy = y - yi;
  const fz = z - zi;
  const u = fx * fx * (3.0 - 2.0 * fx);
  const v = fy * fy * (3.0 - 2.0 * fy);
  const w = fz * fz * (3.0 - 2.0 * fz);
  const L = (a, b, t) => a + (b - a) * t;
  return L(
    L(
      L(rnoise(xi, yi, zi), rnoise(xi + 1, yi, zi), u),
      L(rnoise(xi, yi + 1, zi), rnoise(xi + 1, yi + 1, zi), u),
      v,
    ),
    L(
      L(rnoise(xi, yi, zi + 1), rnoise(xi + 1, yi, zi + 1), u),
      L(rnoise(xi, yi + 1, zi + 1), rnoise(xi + 1, yi + 1, zi + 1), u),
      v,
    ),
    w,
  );
}

function fbm(x, y, z) {
  return (vnoise(x / 32.0, y / 32.0, z / 32.0)
    + 0.5 * vnoise(x / 16.0, y / 16.0, z / 16.0)
    + 0.25 * vnoise(x / 8.0, y / 8.0, z / 8.0)) / 1.75;
}

function gatherEllipsoids(minX, maxX, minZ, maxZ) {
  const gx0 = Math.floor((minX - 530) / GRID);
  const gx1 = Math.floor((maxX + 530) / GRID);
  const gz0 = Math.floor((minZ - 530) / GRID);
  const gz1 = Math.floor((maxZ + 530) / GRID);
  const ells = [];
  const add = (ex, ey, ez, a, b, H) => {
    if (ex + a * 1.4 < minX || ex - a * 1.4 > maxX || ez + a * 1.4 < minZ || ez - a * 1.4 > maxZ) return;
    ells.push({ ex, ey, ez, a, b, invA: 1 / a, invB: 1 / b, H });
  };

  for (let gz = gz0; gz <= gz1; gz++) {
    for (let gx = gx0; gx <= gx1; gx++) {
      if (h01(gx, gz, 0) >= 0.85) continue;
      const cx = (gx + 0.5 + 0.6 * (h01(gx, gz, 1) - 0.5)) * GRID;
      const cz = (gz + 0.5 + 0.6 * (h01(gx, gz, 2) - 0.5)) * GRID;
      if (cx + 270 < minX || cx - 270 > maxX || cz + 270 < minZ || cz - 270 > maxZ) continue;
      const sr = h01(gx, gz, 3);
      const s = 0.65 + 0.75 * sr * sr;
      const R = 138.0 * s;
      const H = 140.0 * s;
      let seq = 10;
      const u = () => h01(gx, gz, ++seq);
      const big = [];
      for (let k = 0; k < 5; k++) {
        const t = 2.0 * Math.PI * (k + u() * 0.5) / 5.0;
        const d = 0.55 * R * Math.sqrt(u());
        const a = R * (0.40 + 0.15 * u());
        const e = [cx + d * Math.cos(t), BASE_Y + 0.12 * H, cz + d * Math.sin(t), a, 0.38 * H];
        big.push(e);
        add(e[0], e[1], e[2], e[3], e[4], H);
      }
      for (let k = 0; k < 5; k++) {
        const t = 2.0 * Math.PI * u();
        const d = 0.45 * R * u();
        const a = R * (0.24 + 0.16 * u());
        const y = BASE_Y + H * (0.35 + 0.40 * u()) * (1.0 - 0.3 * d / R);
        const b = Math.min(0.85 * a, 0.45 * H);
        const e = [cx + d * Math.cos(t), y, cz + d * Math.sin(t), a, b];
        big.push(e);
        add(e[0], e[1], e[2], e[3], e[4], H);
      }
      for (const [x, y, z, a, b] of big) {
        for (let k = 0; k < 9; k++) {
          const dy = u();
          const t = 2.0 * Math.PI * u();
          const q = Math.sqrt(1.0 - dy * dy);
          const r = a * (0.22 + 0.14 * u());
          add(x + 0.92 * a * q * Math.cos(t), y + 0.92 * b * dy, z + 0.92 * a * q * Math.sin(t), r, r * 0.85, H);
        }
      }
    }
  }
  return ells;
}

function isFilledWorld(wx, wy, wz) {
  if (wy < BASE_Y || wy >= BASE_Y + MAX_H) return false;
  const ells = gatherEllipsoids(wx - CELL, wx + CELL, wz - CELL, wz + CELL);
  let minD2 = 1e9;
  for (const e of ells) {
    const dx = (wx - e.ex) * e.invA;
    const dy = (wy - e.ey) * e.invB;
    const dz = (wz - e.ez) * e.invA;
    const d2 = dx * dx + dy * dy + dz * dz;
    if (d2 < minD2) minD2 = d2;
  }
  if (minD2 >= 1.96) return false;
  const lift = 14.0 * vnoise(wx / 40.0, 0.0, wz / 40.0);
  if (wy - BASE_Y < lift) return false;
  if (minD2 < 0.3599) return true;
  const d = Math.sqrt(minD2);
  const w = fbm(wx, wy, wz);
  return d < 1.0 + 0.8 * (w - 0.5);
}

function buildVolumetricTile(rx, rz, step = 1) {
  const n = 32 / step;
  const pad = 2;
  const w = n + pad * 2;
  const cs = CELL * step;
  const layers = Math.ceil(MAX_H / cs);
  const ox = rx * 32 * CELL;
  const oz = rz * 32 * CELL;
  const ells = gatherEllipsoids(ox - pad * cs, ox + (n + pad) * cs, oz - pad * cs, oz + (n + pad) * cs);
  const occ = new Uint8Array(w * w * layers);
  const clusterH = new Float32Array(w * w * layers);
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
        const dx = (wx - e.ex) * e.invA, dz = (wz - e.ez) * e.invA;
        if (dx * dx + dz * dz < 1.96) {
          colElls.push(i);
          minY = Math.min(minY, e.ey - e.b * 1.4);
          maxY = Math.max(maxY, e.ey + e.b * 1.4);
        }
      }
      if (!colElls.length || maxY < BASE_Y) continue;
      const lift = 14.0 * vnoise(wx / 40.0, 0.0, wz / 40.0);
      const startL = Math.max(0, Math.floor((Math.max(BASE_Y + lift, minY) - BASE_Y) / cs));
      const topL = Math.min(layers, Math.ceil((maxY - BASE_Y) / cs));
      for (let y = startL; y < topL; y++) {
        const wy = BASE_Y + (y + 0.5) * cs;
        if (wy - BASE_Y < lift) continue;
        let minD2 = 1e9, bestIdx = -1;
        for (const i of colElls) {
          const e = ells[i];
          const dx = (wx - e.ex) * e.invA, dy = (wy - e.ey) * e.invB, dz = (wz - e.ez) * e.invA;
          const d2 = dx * dx + dy * dy + dz * dz;
          if (d2 < minD2) { minD2 = d2; bestIdx = i; }
        }
        if (bestIdx < 0 || minD2 >= 1.96) continue;
        const ok = minD2 < 0.3599 ? true : (Math.sqrt(minD2) < 1.0 + 0.8 * (fbm(wx, wy, wz) - 0.5));
        if (ok) {
          const vi = idx(gx, y, gz);
          occ[vi] = 1;
          clusterH[vi] = ells[bestIdx].H;
        }
      }
    }
  }

  const sunLen = Math.hypot(0.35, 0.85, 0.40);
  const sx = 0.35 / sunLen, sy = 0.85 / sunLen, sz = 0.40 / sunLen;
  const raw = new Float32Array(w * w * layers);
  const aoStepCells = Math.max(1, Math.round(AO_OFFSET_BLOCKS / cs));
  const isO = (xx, yy, zz) => xx >= 0 && xx < w && zz >= 0 && zz < w && yy >= 0 && yy < layers && occ[idx(xx, yy, zz)] !== 0;

  for (let y = 0; y < layers; y++) {
    const wy = BASE_Y + (y + 0.5) * cs;
    for (let z = 0; z < n; z++) {
      const gz = z + pad, wz = oz + (z + 0.5) * cs;
      for (let x = 0; x < n; x++) {
        const gx = x + pad, vi = idx(gx, y, gz);
        if (!occ[vi]) continue;
        if (isO(gx,y+1,gz) && isO(gx,y-1,gz) && isO(gx+1,y,gz) && isO(gx-1,y,gz) && isO(gx,y,gz+1) && isO(gx,y,gz-1)) continue;
        const wx = ox + (x + 0.5) * cs;
        let thick = 0;
        for (let k = 1; k <= SUN_STEPS; k++) {
          const d = SUN_STEP_BLOCKS * k;
          const px = wx + sx * d, py = wy + sy * d, pz = wz + sz * d;
          if (py < BASE_Y || py >= BASE_Y + MAX_H) continue;
          const lx = Math.floor((px - ox) / cs), ly = Math.floor((py - BASE_Y) / cs), lz = Math.floor((pz - oz) / cs);
          if (lx >= -pad && lx < n + pad && lz >= -pad && lz < n + pad && ly >= 0 && ly < layers) {
            if (occ[idx(lx + pad, ly, lz + pad)]) thick += 1;
          } else {
            const qx = (Math.floor(px / CELL) + 0.5) * CELL;
            const qy = BASE_Y + (Math.floor((py - BASE_Y) / CELL) + 0.5) * CELL;
            const qz = (Math.floor(pz / CELL) + 0.5) * CELL;
            if (isFilledWorld(qx, qy, qz)) thick += 1;
          }
        }
        let aoHits = 0;
        for (let az = -aoStepCells; az <= aoStepCells; az += aoStepCells * 2) {
          for (let ay = -aoStepCells; ay <= aoStepCells; ay += aoStepCells * 2) {
            const syIdx = y + ay;
            if (syIdx < 0 || syIdx >= layers) continue;
            for (let ax = -aoStepCells; ax <= aoStepCells; ax += aoStepCells * 2) {
              if (occ[idx(gx + ax, syIdx, gz + az)]) aoHits++;
            }
          }
        }
        const ao = aoHits / 8.0;
        const hn = Math.max(0, Math.min(1, (wy - BASE_Y - 0.5 * cs) / clusterH[vi]));
        raw[vi] = Math.max(0, Math.min(1, 0.55 * Math.exp(-0.30 * thick) + 0.30 * hn + 0.30 * (1 - ao)));
      }
    }
  }
  return { n, layers, w, pad, cs, occ, raw, idx, isO };
}

test("Exact 20-point match between Python cloud_reference.py and Java int-overflow + >>> port", () => {
  const pyOut = JSON.parse(execFileSync("python3", ["scripts/python_java_compare.py"], { encoding: "utf8" }));
  assert.equal(pyOut.length, 20);
  let trueCount = 0;
  let falseCount = 0;
  for (const row of pyOut) {
    const javaPortFilled = isFilledWorld(row.wx, row.wy, row.wz);
    assert.equal(
      javaPortFilled,
      row.filled,
      `Mismatch at (${row.wx}, ${row.wy}, ${row.wz}): Python=${row.filled}, JavaPort=${javaPortFilled}`,
    );
    if (row.filled) trueCount++;
    else falseCount++;
  }
  assert.ok(trueCount >= 6 && falseCount >= 6, `Expected mix of filled (${trueCount}) and empty (${falseCount}) test points`);
});

test("Seamless tile borders across x=0/x=31 halo and reference lighting range (#AECBEA -> #DDEBFA -> #FFFFFF)", () => {
  const t0 = buildVolumetricTile(0, 0, 1);
  const t1 = buildVolumetricTile(1, 0, 1);
  const t2 = buildVolumetricTile(2, 1, 1);
  const tNeg = buildVolumetricTile(-1, 0, 1);

  assert.equal(t0.cs, 4);
  for (let y = 0; y < t0.layers; y++) {
    for (let z = 0; z < t0.n; z++) {
      assert.equal(
        t0.occ[t0.idx(31 + t0.pad, y, z + t0.pad)],
        t1.occ[t1.idx(-1 + t1.pad, y, z + t1.pad)],
        `Tile seam mismatch at y=${y}, z=${z}`,
      );
    }
  }

  let minL = 1, maxL = 0, exposed = 0;
  for (const tile of [t0, t1, t2, tNeg]) {
    for (let y = 0; y < tile.layers; y++) {
      for (let z = 0; z < tile.n; z++) {
        for (let x = 0; x < tile.n; x++) {
          const gx = x + tile.pad, gz = z + tile.pad, vi = tile.idx(gx, y, gz);
          if (!tile.occ[vi]) continue;
          const allN = tile.isO(gx,y+1,gz) && tile.isO(gx,y-1,gz) && tile.isO(gx+1,y,gz) && tile.isO(gx-1,y,gz) && tile.isO(gx,y,gz+1) && tile.isO(gx,y,gz-1);
          if (!allN) {
            exposed++;
            if (tile.raw[vi] < minL) minL = tile.raw[vi];
            if (tile.raw[vi] > maxL) maxL = tile.raw[vi];
          }
        }
      }
    }
  }
  assert.ok(exposed > 500, `Expected volumetric surface voxels, got ${exposed}`);
  assert.ok(minL < 0.45, `Expected soft shaded undersides < 0.45, got ${minL}`);
  assert.ok(maxL > 0.85, `Expected crisp white sunlit tops > 0.85, got ${maxL}`);
});

test("Java source preserves exact cloud_reference.py constants, int overflow + >>> hashes, lighting, 4/8 LOD, and 700..2200 fog", () => {
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
  const config = fs.readFileSync("cloudscape/fabric-26.4/src/main/java/com/cloudscape/fabric/FabricConfig.java", "utf8");

  assert.ok(config.includes("cellSizeXZ = 4") && config.includes("cellSizeY = 4") && config.includes("layers = 60") && config.includes("cloudDistance = 2200f"));
  assert.ok(mesher.includes("MAX_CLOUD_HEIGHT = 240f") && mesher.includes("CLUSTER_GRID = 320f") && mesher.includes("DEFAULT_SEED = 1234"));
  assert.ok(mesher.includes(">>> 13") && mesher.includes(">>> 16") && mesher.includes("0.55f * sunlit + 0.30f * hn + 0.30f * (1f - ao)"));
  assert.ok(mesher.includes("0.75f") && mesher.includes("14.0 * vnoise(worldX / 40.0, 0.0, worldZ / 40.0)"));
  assert.ok(engine.includes("chebDist <= 4") && !engine.includes("return 4;"));
  assert.ok(renderer.includes("174f / 255f") && renderer.includes("221f / 255f") && renderer.includes("700f"));
});
