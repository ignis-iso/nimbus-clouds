#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:oit.glsl>

layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in float vertexFade;
layout(location = 3) in vec3 relativePos;
layout(location = 4) in float flashClear;

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec4 CloudOffset;
    vec4 CellSize;
    vec4 LightDir;
    vec4 SunsetColor;
    vec4 SkyTint;
    ivec4 FlowGrid;
    vec4 FlowTime;
    vec4 LayerStyle;
    vec4 TerrainCut;
    ivec4 StormGrid;
    vec4 Planet;
    vec4 Flashes[4];
    vec4 SunSeen;      // x: share of the sun (or moon) seen through the nearer clouds from the camera
};

uniform isamplerBuffer CloudTerrain;

// Whether a point (relative to the camera) is below the top of the terrain under it, plus a margin:
// mountains and buildings cut whatever cloud or rain would show inside them. Cells of 4x4 blocks.
bool belowTerrain(vec3 rel, vec4 grid, float margin) {
    int side = int(grid.w);
    if (side <= 0) {
        return false;
    }

    ivec2 cell = ivec2(floor((rel.xz - grid.xy) * 0.25));
    if (cell.x < 0 || cell.y < 0 || cell.x >= side || cell.y >= side) {
        return false;
    }

    float top = float(texelFetch(CloudTerrain, cell.y * side + cell.x).r);
    return rel.y + grid.z < top + margin;
}

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

vec4 calculateFinalColor(vec4 color) {
    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    #endif
    return color;
}

void main() {
    // Clouds never show inside mountains or buildings, nor right on top of them.
    if (belowTerrain(relativePos, TerrainCut, 2.0)) {
        discard;
    }

    vec4 color = vertexColor;
    // Lightning lights the cloud from within: a bright core around the flash in a wide, faint glow
    // (the light scattering through the cloud, so every face of it alike). Per pixel: a big face lit
    // per vertex would show its triangles.
    float flash = 0.0;
    for (int i = 0; i < 4; i++) {
        if (Flashes[i].w > 0.0) {
            vec3 d = relativePos - Flashes[i].xyz;
            float r2 = dot(d, d);
            float spread = 0.7 * exp(-r2 / (120.0 * 120.0)) + 0.3 * exp(-r2 / (420.0 * 420.0));
            flash += Flashes[i].w * spread;
        }
    }
    // Bluish white, brightening towards white without a hard edge where it would saturate.
    color.rgb = vec3(1.0) - (vec3(1.0) - color.rgb) * exp(-vec3(0.80, 0.84, 1.0) * flash * flashClear * 1.6);
    #ifndef OIT_DEPTH_BOUNDS
    color.a *= vertexFade;
    #endif

    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
    fragColor = calculateFinalColor(color);
    #endif
}
