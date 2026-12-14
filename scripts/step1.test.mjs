import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";

const SEED = 0x5CA1E5n;
const BASE_Y = 192;
const MAX_H = 204;
const CLUSTER_GRID = 156;
const MAX_REACH = 148;
const MAX_R = 1.38;
const MAX_R_SQ = MAX_R * MAX_R;
const MIN_R_SQ = 0.48;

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

function emitCluster(gx, gz, out) {
  let seq = 1;
  const rng = () => random3(gx, seq++, gz);
  if (rng() < 0.30) return null;
  const cx = (gx + 0.14 + 0.72 * rng()) * CLUSTER_GRID;
  const cz = (gz + 0.14 + 0.72 * rng()) * CLUSTER_GRID;
  const kindRoll = rng();
  const kind = kindRoll < 0.32 ? "spire" : kindRoll < 0.68 ? "medium" : "small";
  let maxReach = 0;
  let maxTop = 0;
  let maxHorizR = 0;
  const add = (ex, ey, ez, rx, ry, rz, isMain) => {
    const cap = BASE_Y + MAX_H - 4;
    if (ey + ry * MAX_R > cap) ey = Math.max(BASE_Y + 8, cap - ry * MAX_R);
    const reach = Math.max(Math.abs(ex - cx) + rx * MAX_R, Math.abs(ez - cz) + rz * MAX_R);
    if (reach > maxReach) maxReach = reach;
    if (isMain) {
      if (ey + ry - BASE_Y > maxTop) maxTop = ey + ry - BASE_Y;
      const hr = Math.hypot(ex - cx, ez - cz) + Math.max(rx, rz);
      if (hr > maxHorizR) maxHorizR = hr;
    }
    out.push({ ex, ey, ez, rx, ry, rz, isMain });
  };
  if (kind === "spire") {
    const towerH = lerp(124, 196, rng());
    const scaleXZ = lerp(0.68, 0.90, rng());
    const leanAngle = rng() * Math.PI * 2;
    const leanAmp = lerp(4, 12, rng());
    const baseCount = 3 + Math.floor(rng() * 2);
    for (let i = 0; i < baseCount; i++) {
      const a = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.7;
      const d = (i === 0 ? rng() * 6 : lerp(10, 20, rng())) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(2, 10, rng()), cz + Math.sin(a) * d,
        lerp(18, 26, rng()) * scaleXZ, lerp(16, 24, rng()), lerp(18, 26, rng()) * scaleXZ, true);
    }
    const stackCount = 5 + Math.floor(rng() * 3);
    for (let i = 0; i < stackCount; i++) {
      const t = (i + 0.5) / stackCount;
      const sway = Math.sin(t * Math.PI * 1.35) * leanAmp;
      const sx = cx + Math.cos(leanAngle) * sway + (rng() - 0.5) * 12 * scaleXZ;
      const sz = cz + Math.sin(leanAngle) * sway + (rng() - 0.5) * 12 * scaleXZ;
      const taper = 1.0 - 0.30 * t;
      const rx = lerp(16, 24, rng()) * scaleXZ * taper;
      const rz = lerp(16, 24, rng()) * scaleXZ * taper;
      const ry = lerp(19, 29, rng()) * (1.0 - 0.12 * t);
      add(sx, BASE_Y + lerp(18, towerH - ry * 0.85, t), sz, rx, ry, rz, true);
    }
    const crownCount = 2 + Math.floor(rng() * 2);
    const topSway = Math.sin(Math.PI * 1.35) * leanAmp;
    const topX = cx + Math.cos(leanAngle) * topSway;
    const topZ = cz + Math.sin(leanAngle) * topSway;
    for (let i = 0; i < crownCount; i++) {
      const a = (i / crownCount) * Math.PI * 2 + rng() * 1.2;
      const d = (i === 0 ? rng() * 5 : lerp(6, 13, rng())) * scaleXZ;
      const rx = lerp(11, 17, rng()) * scaleXZ;
      const rz = lerp(11, 17, rng()) * scaleXZ;
      const ry = lerp(12, 19, rng());
      add(topX + Math.cos(a) * d, BASE_Y + towerH - ry * lerp(0.55, 0.95, rng()), topZ + Math.sin(a) * d, rx, ry, rz, true);
    }
    const wispCount = 5 + Math.floor(rng() * 4);
    for (let i = 0; i < wispCount; i++) {
      const a = rng() * Math.PI * 2;
      const high = i < 4;
      const ht = high ? lerp(0.68, 1.06, rng()) : lerp(0.15, 0.65, rng());
      const d = (high ? lerp(14, 34, rng()) : lerp(26, 48, rng())) * scaleXZ;
      add((high ? topX : cx) + Math.cos(a) * d, BASE_Y + towerH * ht, (high ? topZ : cz) + Math.sin(a) * d,
        lerp(4.2, 8.2, rng()), lerp(4.0, 7.5, rng()), lerp(4.2, 8.2, rng()), false);
    }
  } else if (kind === "medium") {
    const scaleXZ = lerp(0.84, 1.12, rng());
    const scaleY = lerp(0.56, 0.84, rng());
    const baseCount = 4 + Math.floor(rng() * 3);
    const midCount = 3 + Math.floor(rng() * 3);
    const topCount = 2 + Math.floor(rng() * 3);
    for (let i = 0; i < baseCount; i++) {
      const a = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.85;
      const d = (i === 0 ? rng() * 10 : lerp(18, 36, rng())) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(2, 10, rng()), cz + Math.sin(a) * d,
        lerp(24, 34, rng()) * scaleXZ, lerp(15, 22, rng()) * scaleY, lerp(24, 34, rng()) * scaleXZ, true);
    }
    for (let i = 0; i < midCount; i++) {
      const a = (i / midCount) * Math.PI * 2 + (rng() - 0.5);
      const d = lerp(10, 32, rng()) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(16, 40, rng()) * scaleY, cz + Math.sin(a) * d,
        lerp(18, 27, rng()) * scaleXZ, lerp(15, 22, rng()) * scaleY, lerp(18, 27, rng()) * scaleXZ, true);
    }
    for (let i = 0; i < topCount; i++) {
      const a = rng() * Math.PI * 2;
      const d = lerp(0, 18, rng()) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(38, 66, rng()) * scaleY, cz + Math.sin(a) * d,
        lerp(13, 21, rng()) * scaleXZ, lerp(12, 19, rng()) * scaleY, lerp(13, 21, rng()) * scaleXZ, true);
    }
    const wispCount = 4 + Math.floor(rng() * 4);
    for (let i = 0; i < wispCount; i++) {
      const a = rng() * Math.PI * 2;
      const ht = rng();
      const d = lerp(34, 62, (1 - 0.4 * ht) * (0.45 + 0.55 * rng())) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(8, 66, ht) * scaleY, cz + Math.sin(a) * d,
        lerp(4.2, 8.5, rng()), lerp(4.0, 7.5, rng()), lerp(4.2, 8.5, rng()), false);
    }
  } else {
    const scaleXZ = lerp(0.58, 0.88, rng());
    const scaleY = lerp(0.42, 0.66, rng());
    const baseCount = 3 + Math.floor(rng() * 2);
    const topCount = 1 + Math.floor(rng() * 2);
    for (let i = 0; i < baseCount; i++) {
      const a = (i / baseCount) * Math.PI * 2 + (rng() - 0.5) * 0.9;
      const d = (i === 0 ? rng() * 6 : lerp(12, 24, rng())) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(2, 8, rng()), cz + Math.sin(a) * d,
        lerp(17, 25, rng()) * scaleXZ, lerp(11, 18, rng()) * scaleY, lerp(17, 25, rng()) * scaleXZ, true);
    }
    for (let i = 0; i < topCount; i++) {
      const a = rng() * Math.PI * 2;
      const d = lerp(0, 13, rng()) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(14, 28, rng()) * scaleY, cz + Math.sin(a) * d,
        lerp(11, 18, rng()) * scaleXZ, lerp(10, 16, rng()) * scaleY, lerp(11, 18, rng()) * scaleXZ, true);
    }
    const wispCount = 2 + Math.floor(rng() * 3);
    for (let i = 0; i < wispCount; i++) {
      const a = rng() * Math.PI * 2;
      const d = lerp(22, 44, rng()) * scaleXZ;
      add(cx + Math.cos(a) * d, BASE_Y + lerp(6, 26, rng()) * scaleY, cz + Math.sin(a) * d,
        lerp(4.0, 7.5, rng()), lerp(3.8, 6.8, rng()), lerp(4.0, 7.5, rng()), false);
    }
  }
  return { kind, maxReach, maxTop, width: maxHorizR * 2 };
}

function desiredLod(chebDist, currentLod) {
  if (currentLod === 1) {
    if (chebDist <= 3) return 1;
    if (chebDist <= 4) return 2;
    return chebDist <= 6 ? 4 : 8;
  }
  if (currentLod === 2) {
    if (chebDist <= 1) return 1;
    if (chebDist <= 5) return 2;
    return chebDist <= 6 ? 4 : 8;
  }
  if (currentLod === 4) {
    if (chebDist <= 1) return 1;
    if (chebDist <= 3) return 2;
    if (chebDist <= 7) return 4;
    return 8;
  }
  if (currentLod === 8) {
    if (chebDist <= 1) return 1;
    if (chebDist <= 3) return 2;
    if (chebDist <= 5) return 4;
    return 8;
  }
  if (chebDist <= 2) return 1;
  if (chebDist <= 4) return 2;
  if (chebDist <= 6) return 4;
  return 8;
}

test("Step 1 clusters produce tall narrow 100-200 block towers among smaller clouds with zero border cutoff", () => {
  const ells = [];
  let spires = 0;
  let mediums = 0;
  let smalls = 0;
  let worstReach = 0;
  let tallNarrowSpires = 0;
  for (let gz = -10; gz < 10; gz++) {
    for (let gx = -10; gx < 10; gx++) {
      const info = emitCluster(gx, gz, ells);
      if (!info) continue;
      if (info.maxReach > worstReach) worstReach = info.maxReach;
      if (info.kind === "spire") {
        spires++;
        assert.ok(info.maxTop >= 100 && info.maxTop <= 200, `Spire height ${info.maxTop} out of 100-200 range`);
        if (info.maxTop / info.width >= 1.35) tallNarrowSpires++;
      } else if (info.kind === "medium") {
        mediums++;
      } else {
        smalls++;
      }
    }
  }
  assert.ok(worstReach < MAX_REACH, `Max cluster reach ${worstReach} exceeded MAX_CLUSTER_REACH ${MAX_REACH}`);
  assert.ok(spires >= 50 && mediums >= 80 && smalls >= 60, `Expected balanced 3-archetype mix`);
  assert.ok(tallNarrowSpires / spires >= 0.85, `Expected most spires to be tall & narrow`);
});

test("4-tier LOD (1/2/4/8) divides VOLUME_REGION_CELLS evenly and obeys hysteresis", () => {
  for (const step of [1, 2, 4, 8]) {
    assert.equal(32 % step, 0);
  }
  assert.equal(desiredLod(0, 0), 1);
  assert.equal(desiredLod(3, 1), 1);
  assert.equal(desiredLod(4, 1), 2);
  assert.equal(desiredLod(5, 2), 2);
  assert.equal(desiredLod(6, 2), 4);
  assert.equal(desiredLod(7, 4), 4);
  assert.equal(desiredLod(8, 4), 8);
  assert.equal(desiredLod(6, 8), 8);
  assert.equal(desiredLod(5, 8), 4);
});

test("Java sources and config match Step 1 constants and day palette", () => {
  const mesher = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
  const engine = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
  const renderer = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");
  const settings = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudSettings.java", "utf8");
  const cfg = JSON.parse(fs.readFileSync("cloudscape/fabric-26.4/run/config/cloudscape.json", "utf8"));

  assert.ok(mesher.includes("MAX_CLOUD_HEIGHT = 204f"));
  assert.ok(mesher.includes("lodStep == 4 ? 4 : 8"));
  assert.ok(engine.includes("if (currentLod == 8)"));
  assert.ok(settings.includes("cloudDistance = 1536f"));
  assert.ok(renderer.includes("146f / 255f") && renderer.includes("193f / 255f"));
  assert.ok(renderer.includes("fogEnd * 0.48f"));
  assert.equal(cfg.layers, 51);
  assert.equal(cfg.cloudDistance, 1536.0);
});
