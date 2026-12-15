<h1>PixlSky — Volumetric Blocky 3D Clouds</h1>

<p><strong>PixlSky</strong> replaces Minecraft's flat cloud layer with towering,
wind-drifted 3D voxel cloud formations shaded by sunlight, time of day, and
weather — completely client-side.</p>

<hr>

<h3>Key Features</h3>
<ul>
<li><b>True 3D voxel volume</b> — Multi-lump cloud towers rise up to
<b>240 blocks tall</b> (<code>4×4×4</code> voxels up close with automatic
<code>8</code>-block distance LOD on Minecraft 26.4), meshed off-thread with
face culling and greedy quad merging so frame rates stay smooth.</li>
<li><b>Volumetric sunlight &amp; crevice AO</b> — Exposed faces run an
<b>8-step sun transmittance march</b> plus crevice ambient occlusion across a
3-stop sky palette (<code>#AECBEA</code> shadow → <code>#DDEBFA</code> mid →
<code>#FFFFFF</code> sunlit), paired on 26.4 with a depth-prepassed soft-edge
pass so inner cube faces never show through.</li>
<li><b>Horizon sky-fog fade</b> — Clouds extend out to <b>2200 blocks</b> and
blend smoothly into the sky gradient from 700 to 2200 blocks.</li>
<li><b>Time &amp; weather reactive</b> — Shifts across noon, warm sunset, and
moonlit night, and darkens naturally under rain and thunderstorms.</li>
<li><b>Smooth wind drift</b> — Clouds drift across the sky without stretching
or distorting voxel silhouettes.</li>
<li><b>Iris / Oculus Shaders, Distant Horizons &amp; Voxy support</b> — Skips
shader shadow passes, registers MC 26.4 pipelines with Iris (with vanilla
fallback), preserves shaderpack fog uniforms, auto-suppresses Distant Horizons'
built-in cloud layer, and expands cloud distance when Distant Horizons or Voxy
is active.</li>
<li><b>OptiFine-aware</b> — Automatically detects OptiFine and stands aside so
the two never conflict; override in config anytime if you want PixlSky to
render instead.</li>
<li><b>Client-side only</b> — Zero server installation required; works on
vanilla and modded multiplayer servers.</li>
</ul>

<h3>Versions &amp; Installation</h3>
<ul>
<li><b>Fabric 26.4:</b> Requires Fabric Loader <code>0.20.1+</code>, Fabric API
<code>0.169.3+26.4+</code>, and Java 25+. Includes the full volumetric 3D
density mesher and depth-prepassed soft-edge pipeline.</li>
<li><b>Fabric 26.3:</b> Requires Fabric Loader <code>0.20.1+</code>, Fabric API
<code>0.169.0+26.3+</code>, and Java 25+. Uses the submit-based translucent quad
renderer.</li>
<li><b>Fabric 1.21.1:</b> Requires Fabric Loader <code>0.16+</code>, Fabric API
<code>0.116.19+1.21.1+</code>, and Java 21+.</li>
<li><b>Forge 1.21.1:</b> Requires Forge <code>52.x</code> and Java 21+.</li>
</ul>
<p>Drop the matching jar into <code>.minecraft/mods/</code>. No server install
needed.</p>

<h3>Configuration</h3>
<p>Fabric: <code>config/pixlsky.json</code> <em>(migrates existing
<code>cloudscape.json</code> automatically)</em><br>
Forge (1.21.1): <code>config/pixlsky-client.toml</code></p>

<table>
<tr><th>Option</th><th>Default</th><th>Effect</th></tr>
<tr><td><code>enabled</code></td><td><code>true</code></td><td>Master toggle for PixlSky clouds</td></tr>
<tr><td><code>baseY</code></td><td><code>192</code></td><td>World Y height of the bottom cloud layer</td></tr>
<tr><td><code>cellSizeXZ</code></td><td><code>4</code></td><td>Horizontal voxel size in blocks (<code>16</code> on Forge 1.21.1)</td></tr>
<tr><td><code>cellSizeY</code></td><td><code>4</code></td><td>Vertical voxel size in blocks (<code>8</code> on Forge 1.21.1)</td></tr>
<tr><td><code>layers</code></td><td><code>60</code></td><td>Max cloud stack height in voxels (<code>5</code> on Forge 1.21.1)</td></tr>
<tr><td><code>density</code></td><td><code>0.55</code></td><td>Coverage threshold (higher = fewer clouds)</td></tr>
<tr><td><code>cloudDistance</code></td><td><code>2200</code></td><td>Render and sky-fog distance in blocks (<code>768</code> on Forge 1.21.1)</td></tr>
<tr><td><code>windSpeed</code></td><td><code>3.0</code></td><td>Drift speed in blocks per second</td></tr>
<tr><td><code>alpha</code></td><td><code>1.0</code></td><td>Base opacity (<code>0.78</code> on Forge 1.21.1)</td></tr>
<tr><td><code>rainDarkening</code></td><td><code>0.5</code></td><td>Storm and rain darkening factor (<code>0..1</code>)</td></tr>
<tr><td><code>nightBrightness</code></td><td><code>0.3</code></td><td>Nighttime brightness multiplier</td></tr>
<tr><td><code>respectOptiFine</code></td><td><code>true</code></td><td>Yield automatically when OptiFine is present</td></tr>
<tr><td><code>forceVanillaCloudsOff</code></td><td><code>true</code></td><td>Force vanilla Clouds OFF while active</td></tr>
<tr><td><code>shaderSupport</code></td><td><code>true</code></td><td>Iris / Oculus shader compatibility (shadow guard, pipeline mapping, shader-safe fog)</td></tr>
<tr><td><code>yieldToShaderClouds</code></td><td><code>false</code></td><td>Stand aside when an active shaderpack should draw its own clouds</td></tr>
<tr><td><code>distantHorizonsSupport</code></td><td><code>true</code></td><td>Enable Distant Horizons LOD compatibility</td></tr>
<tr><td><code>voxySupport</code></td><td><code>true</code></td><td>Enable Voxy LOD compatibility</td></tr>
<tr><td><code>disableLodModClouds</code></td><td><code>true</code></td><td>Suppress Distant Horizons' built-in cloud layer while active</td></tr>
<tr><td><code>lodCloudDistance</code></td><td><code>0.0</code></td><td>Cloud distance override with DH / Voxy (<code>0</code> = auto LOD horizon)</td></tr>
</table>

<h3>License</h3>
<p>MIT Licensed. Original from-scratch implementation — no code or assets from
any other mod.</p>
