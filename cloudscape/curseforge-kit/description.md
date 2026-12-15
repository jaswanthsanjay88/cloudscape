# PixlSky — volumetric blocky 3D clouds

**PixlSky** replaces Minecraft's flat cloud layer with large, volumetric,
three-dimensional blocky clouds that drift with the wind. Fully client-side,
works on Fabric and Forge, and ships with a plain resource pack for vanilla
players.

<h3>Features</h3>
<ul>
<li><b>Volumetric 3D clouds</b> — multi-lump 3D cloud formations meshed
off-thread with face culling, greedy quad merging, and 4-block detail up close
(8-block LOD in the distance).</li>
<li><b>Sunlit volumetric shading &amp; AO</b> — 8-step sun transmittance
marching, crevice ambient occlusion, height-graded 3-stop shading, and smooth
horizon sky-fog blending.</li>
<li><b>Wind drift</b> — clouds drift smoothly across the sky without
stretching voxel shapes.</li>
<li><b>Weather &amp; time aware</b> — rain dims and pales the layer; sunset and
night shift smoothly across warm horizon light and moonlit blue.</li>
<li><b>Configurable</b> — voxel size, stack height, density, wind speed,
render distance, and more.</li>
<li><b>OptiFine-aware</b> — auto-detects OptiFine and steps aside so nothing
fights; override in the config if you want PixlSky to win.</li>
<li><b>Client-only</b> — zero server impact, works on vanilla servers.</li>
</ul>

<h3>Installation</h3>
<p><b>Fabric:</b> Matching Fabric Loader + Fabric API, jar in <code>mods/</code>.<br>
<b>Forge (1.21.1):</b> Forge 52.x + jar in <code>mods/</code>.<br>
<b>Vanilla:</b> use the included resource-pack zip — blocky cloud texture with
no loader required (best with OptiFine or shaders).</p>

<h3>Configuration</h3>
<table>
<tr><th>Option</th><th>Default</th><th>Effect</th></tr>
<tr><td>enabled</td><td>true</td><td>master switch</td></tr>
<tr><td>baseY</td><td>192</td><td>bottom cloud layer Y</td></tr>
<tr><td>cellSizeXZ</td><td>4</td><td>horizontal voxel size in blocks (16 on Forge 1.21.1)</td></tr>
<tr><td>cellSizeY</td><td>4</td><td>vertical voxel size in blocks (8 on Forge 1.21.1)</td></tr>
<tr><td>layers</td><td>60</td><td>vertical stack height in voxels (5 on Forge 1.21.1)</td></tr>
<tr><td>density</td><td>0.55</td><td>coverage threshold (higher = fewer clouds)</td></tr>
<tr><td>cloudDistance</td><td>2200</td><td>render/fog distance in blocks (768 on Forge 1.21.1)</td></tr>
<tr><td>windSpeed</td><td>3.0</td><td>drift speed in blocks/sec</td></tr>
<tr><td>alpha</td><td>1.0</td><td>base opacity (0.78 on Forge 1.21.1)</td></tr>
<tr><td>rainDarkening</td><td>0.5</td><td>storm darkening factor</td></tr>
<tr><td>nightBrightness</td><td>0.3</td><td>nighttime brightness multiplier</td></tr>
<tr><td>respectOptiFine</td><td>true</td><td>yield when OptiFine is present</td></tr>
<tr><td>forceVanillaCloudsOff</td><td>true</td><td>force vanilla Clouds OFF while active</td></tr>
</table>

<p>Fabric: <code>config/pixlsky.json</code> · Forge:
<code>config/pixlsky-client.toml</code></p>

<h3>License</h3>
<p>MIT. This is an original, from-scratch implementation — no code or assets
from any other mod.</p>
