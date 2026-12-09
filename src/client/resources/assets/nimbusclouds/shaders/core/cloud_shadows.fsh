#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>

// Shadows of the clouds on whatever the world has drawn (see CloudShadows): each pixel follows the
// light up to the plane at the base of the clouds and reads there how much cloud is in the way.
layout(std140) uniform CloudShadowInfo {
    vec4 ShadowMap;    // fine map near the camera: xy corner relative to the camera, z blocks per texel, w texels per side (0 = none)
    vec4 ShadowFar;    // coarse map out to Voxy's or Distant Horizons' terrain, the same way (0 = none)
    vec4 ShadowLight;  // xyz: direction to the sun (or moon), w: how much a full cloud darkens (0 = none)
    vec4 ShadowPlane;  // x: height of the map's plane relative to the camera, y: highest point shaded, z: slope of the sky cone, w: radius kept level
    vec4 TerrainCut;   // terrain heights (CloudTerrain): xy corner of the grid relative to the camera, z camera y, w cells per side (0 = none)
    vec4 DepthMode;    // x: 1 if depth runs 0..1 in clip space (else -1..1), y: depth where nothing was drawn, z: 1 to fade with all of the game's fog (0: only its environmental fog)
};

uniform sampler2D DepthSampler;
uniform samplerBuffer CloudShadowMap;
uniform samplerBuffer CloudShadowFar;
uniform isamplerBuffer CloudTerrain;

layout(location = 0) in vec4 rayStart;
layout(location = 1) flat in vec4 rayStep;

layout(location = 0) out vec4 fragColor;

float mapTexel(samplerBuffer map, vec4 info, ivec2 t) {
    int side = int(info.w);
    if (t.x < 0 || t.y < 0 || t.x >= side || t.y >= side) {
        return 0.0;
    }

    return texelFetch(map, t.y * side + t.x).r;
}

// How far a point of the plane is inside a map, in texels (negative outside).
float inside(vec4 info, vec2 onPlane) {
    vec2 g = (onPlane - info.xy) / info.z - 0.5;
    return min(min(g.x, g.y), min(info.w - 1.0 - g.x, info.w - 1.0 - g.y));
}

// Cloud in the way above a point of the plane, 0..1 (bilinear).
float cover(samplerBuffer map, vec4 info, vec2 onPlane) {
    vec2 g = (onPlane - info.xy) / info.z - 0.5;
    ivec2 i = ivec2(floor(g));
    vec2 f = g - vec2(i);
    float a = mix(mapTexel(map, info, i), mapTexel(map, info, i + ivec2(1, 0)), f.x);
    float b = mix(mapTexel(map, info, i + ivec2(0, 1)), mapTexel(map, info, i + ivec2(1, 1)), f.x);
    return mix(a, b, f.y);
}

// The fine map where it reaches, handing over to the coarse one towards its edges; each fades out at its own.
float shadowAt(vec2 onPlane) {
    float nearWeight = ShadowMap.w > 0.0 ? smoothstep(0.0, 16.0, inside(ShadowMap, onPlane)) : 0.0;
    float nearCover = nearWeight > 0.0 ? cover(CloudShadowMap, ShadowMap, onPlane) : 0.0;
    if (ShadowFar.w <= 0.0 || nearWeight >= 1.0) {
        return nearCover * nearWeight;
    }

    float farWeight = smoothstep(0.0, 8.0, inside(ShadowFar, onPlane));
    float farCover = farWeight > 0.0 ? cover(CloudShadowFar, ShadowFar, onPlane) * farWeight : 0.0;
    return mix(farCover, nearCover, nearWeight);
}

// Same as the clouds' skyDrop: far away the clouds are drawn lower, and they are not shaded either.
float skyDrop(vec2 xz) {
    float d = length(xz) - ShadowPlane.w;
    float knee = max(ShadowPlane.w * 0.65, 1.0);
    return ShadowPlane.z * (d <= 0.0 ? 0.0 : d < knee ? d * d / (2.0 * knee) : d - 0.5 * knee);
}

// How open to the sky a point is: on the ground, on roofs and on the mobs walking there 1; caves, rooms
// and anything well below the top of the terrain around it 0 (their light does not come from the sky).
float openSky(vec3 rel) {
    int side = int(TerrainCut.w);
    if (side <= 0) {
        return 1.0;
    }

    ivec2 cell = ivec2(floor((rel.xz - TerrainCut.xy) * 0.25));
    if (cell.x < 0 || cell.y < 0 || cell.x >= side || cell.y >= side) {
        return 1.0;
    }

    int top = texelFetch(CloudTerrain, cell.y * side + cell.x).r;
    // Terrain never seen: nothing to go by.
    if (top < -30000) {
        return 1.0;
    }

    // The top of a 4x4 cell may be a tree or a wall next to the ground: only deep below it is covered.
    return 1.0 - smoothstep(4.0, 16.0, float(top) - (rel.y + TerrainCut.z));
}

void main() {
    float depth = texelFetch(DepthSampler, ivec2(gl_FragCoord.xy), 0).r;
    // The sky.
    if (abs(depth - DepthMode.y) < 1.0e-7) {
        discard;
    }

    float z = DepthMode.x > 0.5 ? depth : depth * 2.0 - 1.0;
    vec4 world = rayStart + rayStep * z;
    vec3 rel = world.xyz / world.w;

    // The clouds themselves, and anything up among them.
    if (rel.y > ShadowPlane.y - skyDrop(rel.xz)) {
        discard;
    }

    vec2 onPlane = rel.xz + ShadowLight.xz / ShadowLight.y * (ShadowPlane.x - rel.y);
    float shade = shadowAt(onPlane) * ShadowLight.w;
    if (shade < 0.002) {
        discard;
    }

    shade *= openSky(rel);
    // Fog already covers what is far away (or under water): the shadow fades with it.
    if (FogColor.a > 0.0) {
        // Distant Horizons' terrain has its own fog at its own distance, already in the picture.
        float renderStart = DepthMode.z > 0.5 ? FogRenderDistanceStart : 1.0e30;
        float renderEnd = DepthMode.z > 0.5 ? FogRenderDistanceEnd : 1.0e30;
        float fog = total_fog_value(fog_spherical_distance(rel), fog_cylindrical_distance(rel), FogEnvironmentalStart, FogEnvironmentalEnd, renderStart, renderEnd);
        shade *= 1.0 - fog * FogColor.a;
    }

    if (shade < 0.002) {
        discard;
    }

    fragColor = vec4(vec3(1.0 - shade), 1.0);
}
