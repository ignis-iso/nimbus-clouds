#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>

// Brings the fog, walked at half resolution (see volumetric_fog.fsh), up to the full screen and blends
// it over the frame (premultiplied). Each pixel blends the four half-size texels around it, each by how
// close it is and by how close the depth it walked to is to this pixel's own: fog that stopped at a
// tree in front never bleeds onto the hill behind it, nor the hill's onto the tree.
layout(std140) uniform FogInfo {
    vec4 Params;   // x: 1 when depth is 0..1 in NDC
    vec4 Cam;
    vec4 Grid;
    vec4 Dens;
    vec4 Noise;
    vec4 Near;
    vec4 Near2;    // yz: size of the half-resolution target
    vec4 Ambient;
    vec4 Sun;
    vec4 SunDir;
};

uniform sampler2D DepthSampler;
uniform sampler2D FogHalf;

layout(location = 0) out vec4 fragColor;

// Distance along the view axis of what a pixel shows (the sky: very far).
float viewDistance(ivec2 p) {
    float depth = texelFetch(DepthSampler, p, 0).r;
    float z = Params.x > 0.5 ? depth : depth * 2.0 - 1.0;
    float d = z + ProjMat[2][2];
    return abs(d) < 1.0e-9 ? 1.0e9 : min(abs(ProjMat[3][2] / d), 1.0e9);
}

void main() {
    ivec2 full = textureSize(DepthSampler, 0);
    ivec2 halfSize = textureSize(FogHalf, 0);
    vec2 scale = vec2(full) / vec2(halfSize);
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float here = viewDistance(pixel);

    vec2 h = (vec2(pixel) + 0.5) / scale - 0.5;
    ivec2 base = ivec2(floor(h));
    vec2 f = h - vec2(base);
    vec4 sum = vec4(0.0);
    float weights = 0.0;
    vec4 closest = vec4(0.0);
    float closestGap = 1.0e30;
    for (int k = 0; k < 4; k++) {
        ivec2 o = ivec2(k & 1, k >> 1);
        ivec2 t = clamp(base + o, ivec2(0), halfSize - 1);
        // The same pixel the fog walked from for this texel (see sourcePixel in volumetric_fog.fsh).
        ivec2 source = min(ivec2(floor((vec2(t) + 0.5) * scale)), full - 1);
        float gap = abs(viewDistance(source) - here) / max(here, 1.0e-3);
        vec4 fog = texelFetch(FogHalf, t, 0);
        float bilinear = (o.x == 1 ? f.x : 1.0 - f.x) * (o.y == 1 ? f.y : 1.0 - f.y);
        float similar = 1.0 / (1.0 + gap * gap * 400.0);
        float w = max(bilinear, 1.0e-3) * similar;
        sum += fog * w;
        weights += w;
        if (gap < closestGap) {
            closestGap = gap;
            closest = fog;
        }
    }

    // No texel walked to anything like this pixel's depth (a thin twig, a fence): take the nearest match.
    vec4 color = weights > 0.02 ? sum / weights : closest;
    if (color.a < 0.002) {
        discard;
    }

    fragColor = color;
}
