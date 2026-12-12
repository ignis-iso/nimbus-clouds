#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// Curtains of rain under the clouds, seen from afar (see RainShafts). Face layout, 8 bytes:
//   0-1: x (int16)   2-3: z (int16)   4: cloud base layer | outline angle (low 2 bits) << 6
//   5: dir | rain (1..3) << 3 | outline angle (high 2 bits) << 5
//   6, 7: the curtain at the quad's two ends (low, high x or z): how much rain it stands for (0..63,
//         already faded towards the edge of the raining area) << 2 | how much of it is snow (0..3)
// The outline angle (16 steps from +x towards +z) is the smoothed outward direction of the raining
// area: curtains fade edge-on and lay out their streaks along it, so the staircase of voxel faces
// does not show as stripes.
layout(std140) uniform CloudInfo {
    vec4 CloudColor;   // vanilla cloud colour (time of day, rain)
    vec4 Origin;       // xyz: mesh origin relative to the camera, w: height of the ground below the rain, relative to the camera
    vec4 CellSize;     // xyz: voxel size in blocks, w: spacing of the slices through the rain, in blocks
    vec4 LightDir;     // xyz: direction to the sun (or moon), w: strength
    vec4 SunsetColor;  // rgb: sunrise/sunset colour, w: amount
    vec4 SkyTint;      // rgb: hue of the sky, w: where this mesh fades out, in blocks (0 = it does not)
    ivec4 FlowGrid;    // local wind grid, as for the clouds
    vec4 FlowTime;     // x: seconds since the mesh was built, y: seconds (animation), zw: slant of the rain, blocks sideways per block of fall
    vec4 RainStyle;    // x: opacity, y: distance over which haze builds up, z: vanilla cloud range, w: extinction of the heaviest rain, per block
    vec4 TerrainCut;   // terrain heights, as for the clouds
    vec4 Planet;       // the slope of the sky, as for the clouds (x slope, w level radius)
};

uniform isamplerBuffer CloudFaces;

layout(location = 0) out vec3 relativePos;
layout(location = 1) out vec4 vertexColor;
layout(location = 2) out vec3 rainCoord;
layout(location = 3) out vec2 faceNormal;
layout(location = 4) out float snowFlag;

#ifdef PACK_SKY
// Over a shader pack: the pack's sky (see SkyProbe and volumetric_clouds.vsh), and what the haze
// fades into (rgb: the sky right behind, a: how far to trust it).
uniform sampler2D SkyProbe;
layout(location = 5) out vec4 packSky;

vec3 hueOf(vec3 c) {
    return c / max(max(c.r, c.g), max(c.b, 1.0e-3));
}
#endif

const int packedX = 0xF03CC3;
const int packedY = 0x6666F0;
const int packedZ = 0xC3F066;

vec3 corner(int index) {
    return vec3(float((packedX >> index) & 1), float((packedY >> index) & 1), float((packedZ >> index) & 1));
}

int fetchByte(int index) {
    return texelFetch(CloudFaces, index).r;
}

vec2 flowNode(ivec2 n) {
    int b = FlowGrid.w + (n.y * FlowGrid.z + n.x) * 2;
    return vec2(float(fetchByte(b)), float(fetchByte(b + 1))) / 16.0;
}

vec2 flowAt(vec2 cell) {
    if (FlowGrid.z < 2) {
        return vec2(0.0);
    }

    vec2 g = (cell - float(FlowGrid.x)) / float(FlowGrid.y);
    ivec2 i = clamp(ivec2(floor(g)), ivec2(0), ivec2(FlowGrid.z - 2));
    vec2 f = clamp(g - vec2(i), 0.0, 1.0);
    vec2 a = mix(flowNode(i), flowNode(i + ivec2(1, 0)), f.x);
    vec2 b = mix(flowNode(i + ivec2(0, 1)), flowNode(i + ivec2(1, 1)), f.x);
    return mix(a, b, f.y);
}

// The sky slopes down with distance like a shallow cone: level around the camera, then a bend
// into a straight slope, so the farthest clouds touch the horizon. Planet.x: slope, Planet.w: level radius.
float skyDrop(vec2 xz) {
    float d = length(xz) - Planet.w;
    float knee = max(Planet.w * 0.65, 1.0);
    return Planet.x * (d <= 0.0 ? 0.0 : d < knee ? d * d / (2.0 * knee) : d - 0.5 * knee);
}

void main() {
    int quadVertex = gl_VertexIndex % 4;
    int base = (gl_VertexIndex / 4) * 8;

    int cellX = (fetchByte(base) & 255) | (fetchByte(base + 1) << 8);
    int cellZ = (fetchByte(base + 2) & 255) | (fetchByte(base + 3) << 8);
    int layerByte = fetchByte(base + 4) & 255;
    int cellY = layerByte & 63;
    int dirAndRain = fetchByte(base + 5) & 255;
    int outline = (layerByte >> 6) | (((dirAndRain >> 5) & 3) << 2);
    int direction = dirAndRain & 7;
    vec3 c = corner(direction * 4 + quadVertex);
    bool far = (direction < 4 ? c.x : c.z) > 0.5;
    // Blended along the curtain: the rain fades in at the edge of the raining area, and lightens or
    // thickens gradually where showers and storms meet, so seen from below its base has no rim.
    int end = fetchByte(base + (far ? 7 : 6)) & 255;
    float rain = float(end >> 2) / 63.0;
    float snow = float(end & 3) / 3.0;
    vec2 cell = vec2(cellX, cellZ) + c.xz;
    // From a little inside the cloud base (no seam under it) down to the ground.
    float top = Origin.y + (float(cellY) + 1.0) * CellSize.y;
    float bottom = min(Origin.w, top - 8.0);
    bool upper = c.y > 0.5;
    vec3 pos;
    pos.xz = cell * CellSize.xz + Origin.xz + flowAt(cell) * FlowTime.x;
    pos.y = upper ? top : bottom;
    // The wind carries the falling rain downwind: the curtain leans.
    // Snow falls slower than rain, so the same wind carries it further sideways.
    if (!upper) {
        pos.xz += FlowTime.zw * (top - bottom) * (1.0 + snow);
    }

    pos.y -= skyDrop(pos.xz);
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    relativePos = pos;

    // Along the smoothed outline, in blocks: the same coordinate runs on across the steps of the
    // staircase, so the streaks do not break at every corner. Parallel slices get different streaks.
    float angle = float(outline) * 0.39269908;
    faceNormal = vec2(cos(angle), sin(angle));
    vec2 local = cell * CellSize.xz;
    float along = dot(local, vec2(-faceNormal.y, faceNormal.x)) + dot(local, faceNormal) * 0.37;
    rainCoord = vec3(along, upper ? 0.0 : top - bottom, top - bottom);

    // Rain is lit like the shaded underside of the cloud it falls from. Looking towards the sun, the
    // drops scatter its light forward and the curtain shines.
    vec3 skyHue = SkyTint.rgb;
    vec3 glowColor = SunsetColor.rgb;
    #ifdef PACK_SKY
    float trust = texelFetch(SkyProbe, ivec2(0, 9), 0).a;
    vec4 clip = gl_Position;
    vec2 screen = clip.w > 1.0e-3 ? clamp(clip.xy / clip.w * 0.5 + 0.5, 0.0, 1.0) : vec2(0.5, 1.0);
    vec3 behind = textureLod(SkyProbe, vec2((screen.x * 15.0 + 0.5) / 16.0, (screen.y * 8.0 + 0.5) / 10.0), 0.0).rgb;
    // As for the clouds: the pack's sky tints the rain only part of the way.
    skyHue = mix(skyHue, mix(hueOf(texelFetch(SkyProbe, ivec2(1, 9), 0).rgb), vec3(1.0), 0.35), 0.5 * trust);
    glowColor = mix(glowColor, hueOf(texelFetch(SkyProbe, ivec2(2, 9), 0).rgb), 0.5 * trust);
    packSky = vec4(behind, trust);
    #endif
    vec3 shadow = mix(vec3(1.0), skyHue, 0.85) * 0.74;
    vec3 lightColor = mix(vec3(1.0, 0.99, 0.96), glowColor * 1.35, clamp(SunsetColor.w * 1.2, 0.0, 1.0));
    float forward = pow(max(dot(normalize(pos), LightDir.xyz), 0.0), 5.0);
    float lit = clamp((0.2 + 0.65 * forward) * LightDir.w, 0.0, 1.0);
    vec3 color = mix(shadow, lightColor, lit);
    color = mix(color, color * mix(vec3(1.0), glowColor * 1.2, 0.4), SunsetColor.w);
    // Heavy rain is darker: it falls from deep, dark storm clouds.
    color *= mix(1.0, mix(0.72, 0.9, snow), rain);
    // Snow is whiter than rain: the flakes scatter the light that drops let through.
    color = mix(color, max(color, vec3(0.86)), 0.55 * snow);
    snowFlag = snow;
    vertexColor = vec4(clamp(color * CloudColor.rgb, 0.0, 1.0), rain);
}
