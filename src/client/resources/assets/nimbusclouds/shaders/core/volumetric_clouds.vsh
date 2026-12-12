#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// Face layout, 8 signed bytes per face (see CloudMesher):
//   0-1: x (int16)   2-3: z (int16)   4: y | inside << 6   5: dir | storm << 3 | change << 5 (1 appearing, 2 vanishing)
//   6: ao (0..8) | skyOcclusion << 4 (0..15)   7: sunlight (0..15) | sunlight with the previous step's voxels << 4
layout(std140) uniform CloudInfo {
    vec4 CloudColor;   // vanilla cloud colour (time of day, rain): overall brightness
    vec4 CloudOffset;  // xyz: mesh origin relative to the camera, w: opacity
    vec4 CellSize;     // xyz: voxel size in blocks, w: vanilla cloud range in blocks
    vec4 LightDir;     // xyz: direction to the sun (or moon), w: strength
    vec4 SunsetColor;  // rgb: sunrise/sunset colour, w: amount
    vec4 SkyTint;      // rgb: hue of the sky, colours the shaded parts, w: where this mesh fades out, in blocks (0 = it does not: the distant mesh carries on)
    ivec4 FlowGrid;    // local wind grid: x origin (cells), y spacing (cells), z nodes per side (0 = none), w byte offset
    vec4 FlowTime;     // x: seconds since the mesh was built, yz: wind offset at the camera (for inside faces), w: how much the camera is inside a cloud (0..1)
    vec4 LayerStyle;   // x: iridescence (nacreous clouds), y: soft shading (thin clouds lit through), z: distance over which haze builds up (the whole reach of this level), w: cloud level
    vec4 TerrainCut;   // terrain heights (CloudTerrain): xy corner of the grid relative to the camera, z camera y, w cells per side (0 = none)
    ivec4 StormGrid;   // grids over the column corners, y corners per side: x byte offset of the storm darkening, z of where the previous mesh left each corner (-1 = none)
    vec4 Planet;       // x: slope of the sky cone, yz: the mesh's centre cell, w: radius kept level around the camera
    vec4 Flashes[4];   // lightning inside the clouds: xyz where, relative to the camera; w how much it outshines the daylight (0 = none)
    vec4 SunSeen;      // x: share of the sun (or moon) seen through the nearer clouds from the camera
};

uniform isamplerBuffer CloudFaces;

layout(location = 0) out float vertexDistance;
layout(location = 1) out vec4 vertexColor;
layout(location = 2) out float vertexFade;
layout(location = 3) out vec3 relativePos;
layout(location = 4) out float flashClear;

// Unit-cube corners for each face, same packing trick as vanilla's cloud shader:
// bit (dir * 4 + vertex) of each constant is that corner's coordinate.
const int packedX = 0xF03CC3;
const int packedY = 0x6666F0;
const int packedZ = 0xC3F066;

vec3 corner(int index) {
    return vec3(float((packedX >> index) & 1), float((packedY >> index) & 1), float((packedZ >> index) & 1));
}

const vec3[] normals = vec3[](
    vec3(0.0, -1.0, 0.0),
    vec3(0.0, 1.0, 0.0),
    vec3(0.0, 0.0, -1.0),
    vec3(0.0, 0.0, 1.0),
    vec3(-1.0, 0.0, 0.0),
    vec3(1.0, 0.0, 0.0)
);

// How much open sky each face sees: tops are brightest, undersides darkest.
const float[] skyView = float[](0.70, 1.0, 0.86, 0.86, 0.90, 0.90);

// CloudFaces holds four bytes per texel: a face is two texels, and the data after the faces
// starts on whole texels, so a pair of bytes at an even offset is always in one texel.
int fetchByte(int index) {
    return texelFetch(CloudFaces, index >> 2)[index & 3];
}

ivec2 fetchPair(int index) {
    ivec4 t = texelFetch(CloudFaces, index >> 2);
    return (index & 2) == 0 ? t.xy : t.zw;
}

float hash(ivec3 p) {
    int h = p.x * 374761393 + p.y * 668265263 + p.z * 2147483647;
    h = (h ^ (h >> 13)) * 1274126177;
    return float(h & 1023) / 1023.0;
}

// Local wind at a column, in blocks per second (bilinear between the grid nodes).
vec2 flowNode(ivec2 n) {
    int b = FlowGrid.w + (n.y * FlowGrid.z + n.x) * 2;
    return vec2(fetchPair(b)) / 16.0;
}

// The four wind nodes around a column, read once: its corners and its centre all lie between them
// (the nodes are whole cells apart), so every point of the column blends the same four.
ivec2 flowSquare;
vec2 flow00;
vec2 flow10;
vec2 flow01;
vec2 flow11;

void loadFlow(vec2 centre) {
    vec2 g = (centre - float(FlowGrid.x)) / float(FlowGrid.y);
    flowSquare = clamp(ivec2(floor(g)), ivec2(0), ivec2(FlowGrid.z - 2));
    flow00 = flowNode(flowSquare);
    flow10 = flowNode(flowSquare + ivec2(1, 0));
    flow01 = flowNode(flowSquare + ivec2(0, 1));
    flow11 = flowNode(flowSquare + ivec2(1, 1));
}

// Local wind at a point of the loaded column, in blocks per second (bilinear between the nodes).
vec2 flowAt(vec2 cell) {
    vec2 g = (cell - float(FlowGrid.x)) / float(FlowGrid.y);
    vec2 f = clamp(g - vec2(flowSquare), 0.0, 1.0);
    return mix(mix(flow00, flow10, f.x), mix(flow01, flow11, f.x), f.y);
}

// The sky slopes down with distance like a shallow cone: level around the camera, then a bend
// into a straight slope, so the farthest clouds touch the horizon. Planet.x: slope, Planet.w: level radius.
float skyDrop(vec2 xz) {
    float d = length(xz) - Planet.w;
    float knee = max(Planet.w * 0.65, 1.0);
    return Planet.x * (d <= 0.0 ? 0.0 : d < knee ? d * d / (2.0 * knee) : d - 0.5 * knee);
}

// The colours the clouds take from the sky: the game's (CloudInfo, FogColor), or over a shader pack
// the pack's own, read from its frame (see packSky).
vec3 skyHue;       // hue of the sky, colours the shaded parts
vec3 glowColor;    // the light at sunrise and sunset
vec3 horizonColor; // what far clouds fade into
float packAir = 0.0; // over a pack: far clouds fade straight into the sky right behind them
float sunGlare = 0.0; // over a pack: how much of the pack's glow around the sun covers this point

#ifdef PACK_SKY
// The pack's sky (SkyProbe): 16 x 9 regions of the screen, then a summary row (whole sky, upper half,
// lower half). Alpha of the whole: how far to trust it (0: no sky on screen at all).
uniform sampler2D SkyProbe;

vec3 hueOf(vec3 c) {
    return c / max(max(c.r, c.g), max(c.b, 1.0e-3));
}

void packSky(vec4 clip, vec3 pos) {
    float trust = texelFetch(SkyProbe, ivec2(0, 9), 0).a;
    if (trust <= 0.0) {
        return;
    }

    // The sky right behind this corner, from where it lands on the screen.
    vec2 screen = clip.w > 1.0e-3 ? clamp(clip.xy / clip.w * 0.5 + 0.5, 0.0, 1.0) : vec2(0.5, 1.0);
    vec3 behind = textureLod(SkyProbe, vec2((screen.x * 15.0 + 0.5) / 16.0, (screen.y * 8.0 + 0.5) / 10.0), 0.0).rgb;
    vec3 upper = texelFetch(SkyProbe, ivec2(1, 9), 0).rgb;
    vec3 lower = texelFetch(SkyProbe, ivec2(2, 9), 0).rgb;
    // The shaded parts take the hue of the pack's sky overhead (built like the game's, see
    // NimbusCloudRenderer), the light at dusk and dawn the glow of its horizon.
    // Only part of the way: a pack's deep blue (or violet, at dusk) sky made the clouds bluish and flat.
    skyHue = mix(skyHue, mix(hueOf(upper), vec3(1.0), 0.35), 0.5 * trust);
    glowColor = mix(glowColor, hueOf(lower), 0.5 * trust);
    horizonColor = mix(horizonColor, behind, trust);
    packAir = trust;
    // The pack's bloom and glare around the sun (or moon) are already in its frame, on the sky and on
    // the terrain: the clouds near that direction take the same glow, from the sky right behind them,
    // instead of standing dark in front of it. Broad like a lens glow, strongest towards the light.
    float toLight = max(dot(normalize(pos), LightDir.xyz), 0.0);
    float glare = toLight * toLight;
    glare *= glare;
    glare *= glare;
    // Behind clouds the sun has no glare: the pack drew it anyway, not knowing of them.
    sunGlare = trust * 0.8 * glare * smoothstep(-0.1, 0.05, LightDir.y) * SunSeen.x;
}
#endif

// Aerial perspective. Between the eye and a far cloud the air scatters light towards the eye: it
// lifts the dark parts (storm bases do not stay black kilometres away) and tints everything with the
// blue of the sky, building up exponentially from a few hundred blocks out, as real air does. Towards
// the end of the reach the colour of the horizon takes over. Less blue at sunrise and sunset, when
// the horizon glows. hazeMax: how far it goes at most (giant storms stand out a little more).
vec3 aerialPerspective(vec3 color, float horizontal, float hazeEnd, float hazeMax) {
    float luminance = dot(horizonColor, vec3(0.299, 0.587, 0.114));
    // The sky's hue at the horizon's brightness: blue by day, deep blue at night, never brighter than the horizon.
    vec3 hue = skyHue / max(dot(skyHue, vec3(0.299, 0.587, 0.114)), 0.05);
    vec3 air = mix(horizonColor, clamp(hue * luminance, 0.0, 1.0), 0.55 * (1.0 - 0.7 * SunsetColor.w) * (1.0 - packAir));
    float scattered = 1.0 - exp(-horizontal / 1600.0);
    float horizon = smoothstep(hazeEnd * 0.25, hazeEnd, horizontal);
    vec3 inscatter = mix(air, horizonColor, horizon);
    return mix(color, inscatter, hazeMax * max(0.75 * scattered, horizon));
}

void main() {
    flashClear = 1.0;
    int quadVertex = gl_VertexIndex % 4;
    int base = (gl_VertexIndex / 4) * 2;
    ivec4 head = texelFetch(CloudFaces, base);
    ivec4 tail = texelFetch(CloudFaces, base + 1);

    int cellX = (head.x & 255) | (head.y << 8);
    int cellZ = (head.z & 255) | (head.w << 8);
    int yAndInside = tail.x;
    int dirAndStorm = tail.y;
    int occlusion = tail.z;
    int sunByte = tail.w;

    int cellY = yAndInside & 63;
    bool inside = (yAndInside & 64) != 0;
    int direction = dirAndStorm & 7;
    float storm = float((dirAndStorm >> 3) & 3) / 3.0;
    int change = (dirAndStorm >> 5) & 3;
    float ao = float(occlusion & 15) / 8.0;
    float skyOcclusion = float((occlusion >> 4) & 15) / 15.0;
    // Thin high clouds let the light through: their self-shadowing is mostly washed out.
    // The shape changes in steps of 10 s (FlowGrid.STEP_SECONDS): over each step the light moves from
    // the previous shape's to the new one's, and voxels added or removed fade in or out.
    float morph = clamp(FlowTime.x / 10.0, 0.0, 1.0);
    // A voxel that comes with the new shape grows out of the middle of its cell, and one that goes
    // shrinks into it: each at its own moment of the step, so the cloud billows instead of blinking.
    // Cells in cloud space, the same from one mesh to the next.
    ivec2 worldCell = ivec2(cellX, cellZ) + ivec2(Planet.yz);
    float grown = 1.0;
    if (change != 0) {
        float start = 0.55 * hash(ivec3(worldCell.x, cellY, worldCell.y) * 13 + ivec3(5, 11, 3));
        float g = smoothstep(start, start + 0.45, morph);
        grown = change == 1 ? g : 1.0 - g;
        // Not grown yet, or already gone (about a quarter of these faces at any moment): nothing to
        // draw, so skip the rest of the work (outside the clip volume, no area).
        if (grown <= 0.0) {
            gl_Position = vec4(0.0, 0.0, 2.0, 1.0);
            vertexDistance = 0.0;
            vertexColor = vec4(0.0);
            vertexFade = 0.0;
            relativePos = vec3(0.0);
            return;
        }
    }

    float sun = mix(float((sunByte >> 4) & 15), float(sunByte & 15), morph) / 15.0;
    float sunVisible = mix(sun, 1.0, LayerStyle.y);

    vec3 faceCorner = corner(direction * 4 + (inside ? 3 - quadVertex : quadVertex));
    // The dark base of a storm blends from corner to corner, so it fades into the clouds around it.
    int gridCentre = StormGrid.y / 2 - 1;
    ivec2 gridCorner = clamp(ivec2(cellX, cellZ) + ivec2(faceCorner.xz) + gridCentre, ivec2(0), ivec2(StormGrid.y - 1));
    if (!inside && StormGrid.x >= 0) {
        storm = float(fetchByte(StormGrid.x + gridCorner.y * StormGrid.y + gridCorner.x)) / 60.0;
    }
    vec3 shapeCorner = 0.5 + (faceCorner - 0.5) * grown;
    vec3 pos = (shapeCorner + vec3(cellX, cellY, cellZ)) * CellSize.xyz + CloudOffset.xyz;
    // Each corner moves with the wind where it is. The wind is continuous, so corners shared by
    // neighbouring voxels move together and no crack opens between them (sampling once per column
    // left sub-pixel gaps that sparkled with sky).
    bool flowing = !inside && FlowGrid.z >= 2;
    if (flowing) {
        loadFlow(vec2(cellX, cellZ) + 0.5);
    }
    pos.xz += inside ? FlowTime.yz : flowing ? flowAt(vec2(cellX, cellZ) + faceCorner.xz) * FlowTime.x : vec2(0.0);
    // The wind had carried the previous mesh's voxels a little past whole cells: start from there and
    // settle onto the cells over the step, so nothing jumps when this mesh takes over.
    if (!inside && StormGrid.z >= 0) {
        int b = StormGrid.z + (gridCorner.y * StormGrid.y + gridCorner.x) * 2;
        vec2 settle = vec2(fetchPair(b)) / 200.0;
        pos.xz += settle * CellSize.xz * (1.0 - smoothstep(0.0, 1.0, morph));
    }
    pos.y -= skyDrop(pos.xz);
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    skyHue = SkyTint.rgb;
    glowColor = SunsetColor.rgb;
    horizonColor = FogColor.rgb;
    #ifdef PACK_SKY
    packSky(gl_Position, pos);
    #endif
    relativePos = pos;
    vertexDistance = fog_spherical_distance(pos);
    // Clouds sink into the haze of the horizon with distance and only turn see-through at the very
    // end, where they are almost the colour of the sky. The detailed mesh hands over to the distant
    // one without any fade. Fog closing in (water, blindness, foggy places) cuts every level short.
    float horizontal = length(pos.xz);
    // Fog switched off (the debug toggle) leaves an empty fog buffer: nothing restricts sight then.
    bool fogOff = FogColor.a <= 0.0;
    bool restricted = !fogOff && FogCloudsEnd < CellSize.w * 0.95;
    float fadeEnd = SkyTint.w > 0.0 ? SkyTint.w : 1.0e9;
    float hazeEnd = LayerStyle.z;
    if (restricted) {
        fadeEnd = min(fadeEnd, FogCloudsEnd);
        hazeEnd = min(hazeEnd, FogCloudsEnd);
    }
    vertexFade = 1.0 - smoothstep(fadeEnd * 0.75, fadeEnd, horizontal);

    vec3 normal = inside ? -normals[direction] : normals[direction];
    // Far away, tops, sides and undersides shrink below a pixel and alternate as the camera moves:
    // the contrast between face directions fades with distance, so the distance stays calm.
    // Giant storms are built of much bigger voxels: they keep their relief three times farther.
    float reliefScale = LayerStyle.w > 3.5 ? 3.0 : 1.0;
    float detail = 1.0 - smoothstep(160.0 * reliefScale, 1100.0 * reliefScale, horizontal);

    // Shaded parts take the colour of the sky; hollows and the depths of big towers are deeper.
    float ambientLight = skyView[direction] * (1.0 - 0.30 * ao) * (1.0 - 0.28 * skyOcclusion);
    ambientLight = mix(0.84 * (1.0 - 0.28 * skyOcclusion), ambientLight, 0.25 + 0.75 * detail);
    vec3 shadow = mix(vec3(1.0), skyHue, 0.85) * mix(0.70, 0.97, ambientLight);
    shadow = mix(shadow, mix(vec3(0.94), skyHue, 0.35), LayerStyle.y * 0.6);

    // Direct light: wrapped so faces beside the light still catch some, blocked by cloud in the way.
    float facing = clamp(dot(normal, LightDir.xyz) * 0.65 + 0.35, 0.0, 1.0);
    facing = mix(0.35 + 0.3 * max(LightDir.y, 0.0), facing, 0.3 + 0.7 * detail);
    float direct = facing * sunVisible * LightDir.w;
    vec3 lightColor = mix(vec3(1.0, 0.99, 0.96), glowColor * 1.35, clamp(SunsetColor.w * 1.2, 0.0, 1.0));
    vec3 color = mix(shadow, lightColor, direct);

    // At sunrise and sunset the whole cloud picks up some of the glow.
    // High thin clouds still catch the sun after it has set below: they glow much more.
    float glow = 0.35 + 0.45 * LayerStyle.y;
    color = mix(color, color * mix(vec3(1.0), glowColor * 1.2, glow), SunsetColor.w);

    // A touch of per-voxel variation, like the uneven surface of a real cloud.
    // The wind has moved this voxel from another cell over the step: blend from that cell's touch.
    float variation = hash(ivec3(worldCell.x, cellY, worldCell.y) * 7 + ivec3(direction));
    if (flowing && morph < 1.0 && detail > 0.0) {
        ivec2 oldCell = worldCell - ivec2(round(flowAt(vec2(cellX, cellZ) + 0.5) * 10.0 / CellSize.x));
        variation = mix(hash(ivec3(oldCell.x, cellY, oldCell.y) * 7 + ivec3(direction)), variation, morph);
    }

    color *= 1.0 + detail * (0.04 * variation - 0.02);

    // A storm's dark base loses some of its depth with distance: the air in between lights it up.
    color *= mix(vec3(1.0), vec3(0.40, 0.42, 0.48), storm * (1.0 - 0.6 * smoothstep(300.0, 2500.0, horizontal)));

    float alpha = clamp(CloudColor.a * 1.3, 0.0, 1.0) * CloudOffset.w;
    if (change != 0) {
        alpha *= smoothstep(0.0, 0.35, grown);
    }

    // Nacreous clouds: pastel rainbow bands, faint by day, glowing around sunrise and sunset.
    if (LayerStyle.x > 0.0) {
        // Real nacreous clouds shine once the sun is at or below the horizon, not while it is still up.
        float twilight = smoothstep(0.45, 0.95, SunsetColor.w) * smoothstep(0.25, -0.05, LightDir.y);
        float hue = fract(length(pos.xz) / 1400.0 + float(cellX) * 0.004 + float(cellZ) * 0.003);
        vec3 rainbow = 0.72 + 0.26 * cos(6.28318 * (hue + vec3(0.0, 0.33, 0.67)));
        color = mix(color, rainbow * mix(0.95, 1.2, twilight), LayerStyle.x * 0.55 * twilight);
        alpha *= mix(1.0, 0.35 + 0.9 * twilight, LayerStyle.x);
    }
    // Inside a cloud the nearby voxels become thin mist, so the player can still see where they go.
    float near = mix(0.12, 1.0, smoothstep(6.0, 48.0, length(pos)));
    alpha *= mix(1.0, near, FlowTime.w);
    // Vanilla's cloud colour darkens at dusk; the upper levels are still in sunlight then.
    vec3 dayLight = mix(CloudColor.rgb, max(CloudColor.rgb, vec3(0.9)), LayerStyle.y * clamp(SunsetColor.w * 1.5, 0.0, 1.0));
    color = clamp(color * dayLight, 0.0, 1.0);
    // Aerial perspective: far clouds turn bluish and sink into the colour of the horizon instead of
    // turning see-through. Giant storms stand out a little more from far away, as they do over the
    // plains on a summer evening.
    float hazeMax = LayerStyle.w > 3.5 ? 0.72 : 0.85;
    if (!fogOff) {
        color = aerialPerspective(color, horizontal, hazeEnd, hazeMax);
        // Lightning (lit per pixel, in the fragment shader) fades into the haze like the cloud.
        flashClear = 1.0 - hazeMax * max(0.75 * (1.0 - exp(-horizontal / 1600.0)), smoothstep(hazeEnd * 0.25, hazeEnd, horizontal));
    }
    #ifdef PACK_SKY
    color = mix(color, horizonColor, sunGlare);
    #endif
    vertexColor = vec4(color, alpha);
}
