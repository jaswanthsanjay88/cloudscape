# Cloudscape — big blocky 3D clouds

**Cloudscape** replaces Minecraft's flat cloud layer with large, chunky,
three-dimensional clouds that drift with the wind. Fully client-side, works on
Forge and Fabric, and even ships as a plain resource pack for vanilla players.

<h3>Features</h3>
<ul>
<li><b>Real 3D volume</b> — solid, face-culled cloud geometry with per-face
shading: sunlit tops, soft sides, shaded undersides.</li>
<li><b>Wind drift</b> — clouds slide slowly eastward; motion is quantized to
block steps so shapes never stretch.</li>
<li><b>Weather &amp; time aware</b> — rain dims and pales the layer, night
cools it to moonlit blue.</li>
<li><b>Configurable</b> — cell size, layers, wind speed, render distance,
region radius. Live-reloadable.</li>
<li><b>OptiFine-aware</b> — auto-detects OptiFine and steps aside so nothing
fights; re-enable in the config if you want Cloudscape to win.</li>
<li><b>Client-only</b> — zero server impact, works on vanilla servers.</li>
</ul>

<h3>Installation</h3>
<p><b>Forge:</b> Forge 52.x for 1.21.1 + jar in <code>mods/</code>.<br>
<b>Fabric:</b> Loader 0.16+, Fabric API, jar in <code>mods/</code>.<br>
<b>Vanilla:</b> use the included resource-pack zip — blocky cloud texture with
no loader required (best with OptiFine or shaders).</p>

<h3>Configuration</h3>
<table>
<tr><th>Option</th><th>Default</th><th>Effect</th></tr>
<tr><td>enabled</td><td>true</td><td>master switch</td></tr>
<tr><td>respectOptiFine</td><td>true</td><td>yield when OptiFine is present</td></tr>
<tr><td>regionRadius</td><td>12</td><td>region ring (≈ radius × 192 blocks of sky)</td></tr>
<tr><td>cellSize</td><td>12</td><td>blocks per cloud mega-cell</td></tr>
<tr><td>maxLayers</td><td>3</td><td>stacked layers per column</td></tr>
<tr><td>windSpeed</td><td>1.0</td><td>drift multiplier</td></tr>
<tr><td>cloudDistance</td><td>384</td><td>render/fog distance</td></tr>
<tr><td>cloudHeight</td><td>192</td><td>lowest layer Y</td></tr>
</table>

<p>Forge: <code>config/cloudscape-client.toml</code> · Fabric:
<code>config/cloudscape.json</code></p>

<h3>License</h3>
<p>MIT. This is an original, from-scratch implementation — no code or assets
from any other mod.</p>
