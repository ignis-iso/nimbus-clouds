#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:oit.glsl>

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec4 Origin;
    vec4 CellSize;
    vec4 LightDir;
    vec4 SunsetColor;
    vec4 SkyTint;
    ivec4 FlowGrid;
    vec4 FlowTime;
    vec4 RainStyle;
    vec4 TerrainCut;
    vec4 Planet;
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


layout(location = 0) in vec3 relativePos;
layout(location = 1) in vec4 vertexColor;
layout(location = 2) in vec3 rainCoord;
layout(location = 3) in vec2 faceNormal;
layout(location = 4) in float snowFlag;
#ifdef PACK_SKY
layout(location = 5) in vec4 packSky;
#endif

// What far rain fades into: the horizon (FogColor), or over a shader pack the pack's sky behind it.
vec3 horizonColor;
float packAir = 0.0;

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

float hash(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

float noise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash(i);
    float b = hash(i + vec2(1.0, 0.0));
    float c = hash(i + vec2(0.0, 1.0));
    float d = hash(i + vec2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

vec4 calculateFinalColor(vec4 color) {
    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    #endif
    return color;
}

// Aerial perspective. Between the eye and a far cloud the air scatters light towards the eye: it
// lifts the dark parts (storm bases do not stay black kilometres away) and tints everything with the
// blue of the sky, building up exponentially from a few hundred blocks out, as real air does. Towards
// the end of the reach the colour of the horizon takes over. Less blue at sunrise and sunset, when
// the horizon glows. hazeMax: how far it goes at most (giant storms stand out a little more).
vec3 aerialPerspective(vec3 color, float horizontal, float hazeEnd, float hazeMax) {
    float luminance = dot(horizonColor, vec3(0.299, 0.587, 0.114));
    // The sky's hue at the horizon's brightness: blue by day, deep blue at night, never brighter than the horizon.
    vec3 hue = SkyTint.rgb / max(dot(SkyTint.rgb, vec3(0.299, 0.587, 0.114)), 0.05);
    vec3 air = mix(horizonColor, clamp(hue * luminance, 0.0, 1.0), 0.55 * (1.0 - 0.7 * SunsetColor.w) * (1.0 - packAir));
    float scattered = 1.0 - exp(-horizontal / 1600.0);
    float horizon = smoothstep(hazeEnd * 0.25, hazeEnd, horizontal);
    vec3 inscatter = mix(air, horizonColor, horizon);
    return mix(color, inscatter, hazeMax * max(0.75 * scattered, horizon));
}

void main() {
    horizonColor = FogColor.rgb;
    #ifdef PACK_SKY
    horizonColor = mix(horizonColor, packSky.rgb, packSky.a);
    packAir = packSky.a;
    #endif
    // Rain stops at the ground and on roofs: none falls inside a building or a mountain.
    if (belowTerrain(relativePos, TerrainCut, 0.0)) {
        discard;
    }

    float rain = vertexColor.a;
    // Each curtain stands for the rain between it and the next slice: thicker rain, more opaque.
    float alpha = 1.0 - exp(-RainStyle.w * rain * CellSize.w);
    float depth = rainCoord.y;
    float t = FlowTime.y;

    // Hidden in the cloud base at the top; it thins a little as it nears the ground.
    float h = clamp(depth / max(rainCoord.z, 1.0), 0.0, 1.0);
    alpha *= smoothstep(0.0, 0.03, h) * (1.0 - 0.4 * smoothstep(0.5, 1.0, h));

    // Curtains seen edge-on fade away: the rain has soft sides instead of the outline of its voxels.
    vec2 view = relativePos.xz / max(length(relativePos.xz), 0.001);
    alpha *= smoothstep(0.05, 0.5, abs(dot(view, faceNormal)));

    // Close by, the game's own rain takes over: by horizontal distance, so the curtains right overhead
    // (far away in a straight line, the cloud base is high up) do not show their flat panels when
    // looking up from under the rain. And seen steeply from below, a curtain is a thin sheet whose
    // straight edges would show: it fades out too.
    float horizontal = length(relativePos.xz);
    alpha *= smoothstep(24.0, 140.0, horizontal);
    alpha *= smoothstep(0.35, 0.75, horizontal / max(length(relativePos), 0.001));

    bool fogOff = FogColor.a <= 0.0;
    bool restricted = !fogOff && FogCloudsEnd < RainStyle.z * 0.95;
    float fadeEnd = SkyTint.w > 0.0 ? SkyTint.w : 1.0e9;
    float hazeEnd = RainStyle.y;
    if (restricted) {
        fadeEnd = min(fadeEnd, FogCloudsEnd);
        hazeEnd = min(hazeEnd, FogCloudsEnd);
    }

    #ifndef OIT_DEPTH_BOUNDS
    alpha *= 1.0 - smoothstep(fadeEnd * 0.75, fadeEnd, horizontal);
    #endif
    // Far away the rain sinks into the haze of the horizon along with its cloud.
    float haze = smoothstep(hazeEnd * 0.12, hazeEnd, horizontal);
    alpha *= RainStyle.x * (1.0 - 0.5 * haze);
    // The streaks below at most brighten a curtain 1.6 times: what stays invisible even then (the far
    // fade, curtains seen edge-on or from right below) is dropped before paying for them.
    if (alpha * 1.61 < 0.002) {
        discard;
    }

    // Long soft streaks, finer ones over broad bands, slowly running down. Snow drifts down slowly
    // in soft, rounder flurries instead.
    float rainStreaks = noise(vec2(rainCoord.x / 2.5, (depth - t * 6.0) / 150.0)) * 0.5
        + noise(vec2(rainCoord.x / 11.0 + 3.7, (depth - t * 3.0) / 70.0)) * 0.3
        + noise(vec2(rainCoord.x / 45.0 - 8.1, depth / 400.0 + t * 0.01)) * 0.2;
    float rainLook = clamp(0.15 + 1.6 * (rainStreaks - 0.2), 0.0, 1.6);
    float snowLook = 1.0;
    if (snowFlag > 0.01) {
        float flurries = noise(vec2(rainCoord.x / 7.0, (depth - t * 1.2) / 22.0)) * 0.45
            + noise(vec2(rainCoord.x / 23.0 + 3.7, (depth - t * 0.8) / 60.0)) * 0.35
            + noise(vec2(rainCoord.x / 60.0 - 8.1, depth / 300.0 + t * 0.01)) * 0.2;
        snowLook = clamp(0.35 + 1.2 * (flurries - 0.25), 0.0, 1.4) * 1.15;
    }

    alpha = clamp(alpha * mix(rainLook, snowLook, snowFlag), 0.0, 1.0);

    float hazeMax = 0.85;
    #ifdef PACK_SKY
    // Over a pack only the sky's colour behind the rain is known, not the land's: far rain sinking into
    // the sky's colour laid pale patches over the distant terrain. It thins out into the haze instead.
    if (!fogOff) {
        float hazed = hazeMax * max(0.75 * (1.0 - exp(-horizontal / 1600.0)), smoothstep(hazeEnd * 0.25, hazeEnd, horizontal));
        alpha *= 1.0 - hazed * packAir;
        hazeMax *= 1.0 - packAir;
    }
    #endif
    vec3 color = fogOff ? vertexColor.rgb : aerialPerspective(vertexColor.rgb, horizontal, hazeEnd, hazeMax);
    vec4 result = vec4(color, alpha);

    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, result.a);
    #else
    fragColor = calculateFinalColor(result);
    #endif
}
