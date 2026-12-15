import fs from "node:fs";
import assert from "node:assert";

const javaFiles = [
  "cloudscape/common/com/cloudscape/common/CloudMesher.java",
  "cloudscape/common/com/cloudscape/common/CloudEngine.java",
  "cloudscape/common/com/cloudscape/common/CloudSettings.java",
  "cloudscape/common/com/cloudscape/common/ModCompat.java",
  "cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java",
  "cloudscape/mc-shared-26/com/cloudscape/render/CloudOpaquePipeline.java",
  "cloudscape/mc-shared-26/com/cloudscape/render/BufferMesh.java",
  "cloudscape/fabric-26.4/src/main/java/com/cloudscape/fabric/CloudscapeFabricClient.java",
  "cloudscape/fabric-26.4/src/main/java/com/cloudscape/fabric/FabricConfig.java",
];

for (const file of javaFiles) {
  const src = fs.readFileSync(file, "utf8");
  const stripped = src
    .replace(/\/\*[\s\S]*?\*\//g, "")
    .replace(/\/\/[^\n]*/g, "")
    .replace(/"(?:\\.|[^"\\])*"/g, "\"\"")
    .replace(/'(?:\\.|[^'\\])*'/g, "''");

  let curly = 0;
  let paren = 0;
  let brack = 0;
  for (const ch of stripped) {
    if (ch === "{") curly++;
    else if (ch === "}") curly--;
    if (ch === "(") paren++;
    else if (ch === ")") paren--;
    if (ch === "[") brack++;
    else if (ch === "]") brack--;
    assert(curly >= 0 && paren >= 0 && brack >= 0, `Negative delimiter balance in ${file}`);
  }
  assert.strictEqual(curly, 0, `Unbalanced braces in ${file}`);
  assert.strictEqual(paren, 0, `Unbalanced parentheses in ${file}`);
  assert.strictEqual(brack, 0, `Unbalanced brackets in ${file}`);
}

const mesherSrc = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudMesher.java", "utf8");
const engineSrc = fs.readFileSync("cloudscape/common/com/cloudscape/common/CloudEngine.java", "utf8");
const pipelineSrc = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudOpaquePipeline.java", "utf8");
const rendererSrc = fs.readFileSync("cloudscape/mc-shared-26/com/cloudscape/render/CloudRenderer.java", "utf8");

for (const sym of ["buildVolumeRegion", "marchSunTransmittance", "EDGE_OPACITY", "CORE_OPACITY", "measureSkyCoverPercent"]) {
  assert(mesherSrc.includes(sym), `Missing ${sym} in CloudMesher.java`);
}
for (const sym of ["VOLUME_FLOATS_PER_QUAD", "updateSunDirection", "SUN_RELIGHT_DOT_THRESHOLD"]) {
  assert(engineSrc.includes(sym), `Missing ${sym} in CloudEngine.java`);
}
for (const sym of ["edgeDepthPrepass", "edgeTranslucent", "BlendFunction.TRANSLUCENT"]) {
  assert(pipelineSrc.includes(sym), `Missing ${sym} in CloudOpaquePipeline.java`);
}
for (const sym of ["precomputePaletteStops", "putLitVertex", "resolveRainLevel", "edgeDepthPrepass", "edgeTranslucent"]) {
  assert(rendererSrc.includes(sym), `Missing ${sym} in CloudRenderer.java`);
}
const compatSrc = fs.readFileSync("cloudscape/common/com/cloudscape/common/ModCompat.java", "utf8");
for (const sym of ["isRenderingShadowPass", "assignIrisPipeline", "isDistantHorizonsLoaded", "isVoxyLoaded"]) {
  assert(compatSrc.includes(sym), `Missing ${sym} in ModCompat.java`);
}
assert(!rendererSrc.includes("worldBrightnessJitter"), "Per-cube jitter must be removed from CloudRenderer.java");

console.log(`Verified ${javaFiles.length} Java source files cleanly.`);
