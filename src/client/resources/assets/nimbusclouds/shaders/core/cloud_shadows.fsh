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
    vec4 ShadowMapBefore; // the fine map before the current one, the same way (0 = none): the shadows fade from it
    vec4 ShadowFarBefore; // the same for the coarse map
    vec4 ShadowBlend;  // x: how far the fine map has faded in over the one before, y: the coarse map's, z, w: the light map's sky and block factors
    vec4 SkyCut;       // heights open to the sky, per block (SkyHeights): xy corner relative to the camera, z camera y, w blocks per side (0 = none)
    vec4 LightBox;     // the game's light around the camera (LightVolume): xyz corner relative to the camera, w 1 when there is one
};

uniform sampler2D DepthSampler;
uniform samplerBuffer CloudShadowMap;
uniform samplerBuffer CloudShadowFar;
uniform samplerBuffer CloudShadowMapBefore;
uniform samplerBuffer CloudShadowFarBefore;
uniform isamplerBuffer SkyHeights;
uniform usamplerBuffer LightVolume;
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

// A map's cover faded in over the one before it: the maps are rebuilt a few times a second, and each
// new one takes over gradually, so the shadows glide along instead of stepping.
float blendedCover(samplerBuffer map, vec4 info, samplerBuffer before, vec4 beforeInfo, float blend, vec2 onPlane) {
    float now = cover(map, info, onPlane);
    if (blend >= 1.0 || beforeInfo.w <= 0.0) {
        return now;
    }

    return mix(cover(before, beforeInfo, onPlane), now, blend);
}

// The fine map where it reaches, handing over to the coarse one towards its edges; each fades out at its own.
float shadowAt(vec2 onPlane) {
    float nearWeight = ShadowMap.w > 0.0 ? smoothstep(0.0, 16.0, inside(ShadowMap, onPlane)) : 0.0;
    float nearCover = nearWeight > 0.0
        ? blendedCover(CloudShadowMap, ShadowMap, CloudShadowMapBefore, ShadowMapBefore, ShadowBlend.x, onPlane)
        : 0.0;
    if (ShadowFar.w <= 0.0 || nearWeight >= 1.0) {
        return nearCover * nearWeight;
    }

    float farWeight = smoothstep(0.0, 8.0, inside(ShadowFar, onPlane));
    float farCover = farWeight > 0.0
        ? blendedCover(CloudShadowFar, ShadowFar, CloudShadowFarBefore, ShadowFarBefore, ShadowBlend.y, onPlane) * farWeight
        : 0.0;
    return mix(farCover, nearCover, nearWeight);
}

// Same as the clouds' skyDrop: far away the clouds are drawn lower, and they are not shaded either.
float skyDrop(vec2 xz) {
    float d = length(xz) - ShadowPlane.w;
    float knee = max(ShadowPlane.w * 0.65, 1.0);
    return ShadowPlane.z * (d <= 0.0 ? 0.0 : d < knee ? d * d / (2.0 * knee) : d - 0.5 * knee);
}

// How open to the sky a point is: on the ground, on roofs, on walls and on the mobs out there 1; caves,
// rooms and the ground under an overhang 0 (their light does not come from the sky).
float openSky(vec3 rel) {
    // Block by block around the camera. The point is a surface the camera sees: half a block back
    // towards the camera it is in the air in front of that surface, in the column the light reaches it
    // through (in front of a wall, not inside it; above a floor, under any roof over it).
    int skySide = int(SkyCut.w);
    if (skySide > 0) {
        vec3 p = rel - rel / max(length(rel), 1.0e-3) * 0.5;
        ivec2 b = ivec2(floor(p.xz - SkyCut.xy));
        if (b.x >= 0 && b.y >= 0 && b.x < skySide && b.y < skySide) {
            int top = texelFetch(SkyHeights, b.y * skySide + b.x).r;
            if (top > -30000) {
                // A step or a slab next to the point is not a roof: only well below the top is covered.
                return 1.0 - smoothstep(1.0, 2.5, float(top) - (p.y + SkyCut.z));
            }
        }
    }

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

// The light box (see LightVolume): 10 x 10 chunks, 6 sections high, each section its sky light then
// its block light, two values per byte as the game keeps them.
const ivec3 LIGHT_BOX = ivec3(160, 96, 160);

// Sky (x) and block (y) light of a block of the box, or -1 outside it.
ivec2 lightAt(ivec3 b) {
    if (any(lessThan(b, ivec3(0))) || any(greaterThanEqual(b, LIGHT_BOX))) {
        return ivec2(-1);
    }

    int section = (b.x >> 4) + (b.z >> 4) * 10 + (b.y >> 4) * 100;
    int index = ((b.y & 15) << 8) | ((b.z & 15) << 4) | (b.x & 15);
    int base = section * 4096 + (index >> 1);
    int shift = (index & 1) * 4;
    int sky = int(texelFetch(LightVolume, base).r >> uint(shift)) & 15;
    int blk = int(texelFetch(LightVolume, base + 2048).r >> uint(shift)) & 15;
    return ivec2(sky, blk);
}

// How bright a light level makes things, as the game's light map does (without its gamma).
float brightness(float level) {
    float f = level / 15.0;
    return f / (4.0 - 3.0 * f);
}

// The shadow once only the sky's share of the light is taken away. The light is read in the air in
// front of the surface (half a block back towards the camera), smoothly between blocks like the game's
// smooth lighting; solid blocks (no light at all) are left out. Returns -1 outside the box.
float skyShare(vec3 rel, float shade) {
    if (LightBox.w <= 0.0) {
        return -1.0;
    }

    vec3 p = rel - rel / max(length(rel), 1.0e-3) * 0.5 - LightBox.xyz - 0.5;
    ivec3 b = ivec3(floor(p));
    vec3 f = p - vec3(b);
    vec2 sum = vec2(0.0);
    float weights = 0.0;
    for (int k = 0; k < 8; k++) {
        ivec3 o = ivec3(k & 1, (k >> 1) & 1, k >> 2);
        ivec2 l = lightAt(b + o);
        if (l.x < 0) {
            return -1.0;
        }

        if (l.x + l.y > 0) {
            vec3 w3 = mix(1.0 - f, f, vec3(o));
            float w = w3.x * w3.y * w3.z;
            sum += w * vec2(l);
            weights += w;
        }
    }

    if (weights <= 1.0e-4) {
        return 0.0;
    }

    // As the game's light map: the sky's light and the blocks' added up, then clipped at full. The
    // clouds dim the sky's share only, so a torch or a glowing block keeps what it adds (by day, close to
    // one, the light stays full; at night, under the moon, it hardly changes at all).
    vec2 light = sum / weights;
    float sky = brightness(light.x) * ShadowBlend.z;
    float lamp = brightness(light.y) * ShadowBlend.w;
    float before = min(1.0, sky + lamp);
    if (before < 1.0e-3) {
        return 0.0;
    }

    float after = min(1.0, sky * (1.0 - shade) + lamp);
    return 1.0 - after / before;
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

    float fromSky = skyShare(rel, shade);
    shade = fromSky >= 0.0 ? fromSky : shade * openSky(rel);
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
