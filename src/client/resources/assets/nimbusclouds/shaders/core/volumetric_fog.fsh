#version 330
#extension GL_ARB_separate_shader_objects : require

// Volumetric ground fog made of voxels: walks each pixel's ray voxel by voxel, from the camera to
// whatever the depth buffer holds there (or to the fog's reach, for the sky), adding up the fog each
// voxel holds, and blends the result over the frame (premultiplied). See VolumetricFog for what
// decides how much fog a voxel holds.
//
// Positions are in "map space": x and z in blocks from the fog map's corner, y the world height.

layout(std140) uniform FogInfo {
    vec4 Params;   // x: 1 when depth is 0..1 in NDC, y: how far the fog reaches, z: most the fog may hide, w: optical depth to stop at
    vec4 Cam;      // xyz: the camera in map space
    vec4 Grid;     // x: voxel width, y: voxel height, z: map columns per side, w: thickness of the fog layer
    vec4 Dens;     // x: extinction per block at the thickest, y, z: lowest and highest fog minus camera Y
    vec4 Noise;    // xy: noise origin (map corner minus wind drift, wrapped), zw: map corner in voxel columns (world)
    vec4 Near;     // xyz: corner of the openings box in voxels (world), w: its voxels per side (0: no box)
    vec4 Near2;    // x: its voxels high, yz: size of the half-resolution target
    vec4 Ambient;  // rgb: light from the sky all around
    vec4 Sun;      // rgb: sunlight (or moonlight) scattered by the fog, w: how much it scatters forwards
    vec4 SunDir;   // xyz: towards the sun or moon
};

uniform sampler2D DepthSampler;
// Per voxel column: r = floor + 2048, g = (pool height + 2048) * 8, b = humidity * 65535.
uniform usampler2D FogColumns;
// Near the camera, per voxel: how much of it the fog reaches (side x side tiles stacked by layer).
uniform sampler2D FogOpenings;
// Smooth noise, 2048 blocks per repeat: where the fog gathers into banks.
uniform sampler2D FogNoise;

layout(location = 0) in vec2 texCoord;
layout(location = 1) in vec4 rayBase;
layout(location = 2) flat in vec4 rayDepth;

layout(location = 0) out vec4 fragColor;

const int MAX_STEPS = 96;

float hash(ivec3 c) {
    uint h = uint(c.x) * 0x8da6b343u ^ uint(c.y) * 0xd8163841u ^ uint(c.z) * 0xcb1ab31fu;
    h = (h ^ (h >> 15)) * 0x2c1b3c6du;
    h ^= h >> 12;
    return float(h & 0xffffu) * (1.0 / 65535.0);
}

// Voxels double in width with distance, like the far clouds: detail where it shows.
int levelAt(float t) {
    return t < 48.0 ? 0 : t < 112.0 ? 1 : t < 240.0 ? 2 : t < 496.0 ? 3 : 4;
}

// Extinction per block of a voxel: `cell` in map-space voxels at this level, `width` its width.
float density(ivec3 cell, float width, int level) {
    // The column at the voxel's centre (one column of the base grid stands for a wider voxel).
    vec2 centre = (vec2(cell.xz) + 0.5) * width;
    ivec2 column = ivec2(floor(centre / Grid.x));
    int side = int(Grid.z);
    if (any(lessThan(column, ivec2(0))) || any(greaterThanEqual(column, ivec2(side)))) {
        return 0.0;
    }

    uvec4 c = texelFetch(FogColumns, column, 0);
    if (c.b < 256u || c.r == 0u) {
        return 0.0;
    }

    float bottom = float(cell.y) * Grid.y;
    float floorY = float(c.r) - 2048.0;
    float pool = float(c.g) * 0.125 - 2048.0;
    float n = texture(FogNoise, (centre + Noise.xy) * (1.0 / 2048.0)).r;
    // The layer's top rises and falls with the banks; the fog thins towards it and frays voxel by voxel.
    float top = Grid.w * (0.55 + 0.9 * n);
    float v = clamp(1.0 - (bottom + Grid.y * 0.5 - pool) / top, 0.0, 1.0);
    v *= v;
    ivec3 world = ivec3(cell.x * (1 << level) + int(Noise.z), cell.y, cell.z * (1 << level) + int(Noise.w));
    float keep = smoothstep(0.02, 0.18, v - 0.3 * hash(world));
    if (keep <= 0.0) {
        return 0.0;
    }

    // Where the fog can be: near the camera, block by block (into openings, never through walls);
    // further away, only above the highest block of the column, as the clouds.
    float open;
    ivec3 local = ivec3(world.x, cell.y, world.z) - ivec3(Near.xyz);
    int nearSide = int(Near.w);
    if (level == 0 && nearSide > 0 && all(greaterThanEqual(local, ivec3(0)))
        && local.x < nearSide && local.z < nearSide && local.y < int(Near2.x)) {
        open = texelFetch(FogOpenings, ivec2(local.x, local.z + local.y * nearSide), 0).r;
    } else {
        open = clamp((bottom + Grid.y - floorY) / Grid.y, 0.0, 1.0);
    }

    return Dens.x * (float(c.b) * (1.0 / 65535.0)) * open * keep * (0.35 + 0.65 * v) * (0.5 + n);
}

// The fog is drawn at half the screen's resolution (it is soft, and the walk is the costliest part of
// Nimbus): each texel walks the ray of one full-size pixel, the one fog_upsample compares depths with.
// Near2.yz: the size of the half-size target.
ivec2 sourcePixel() {
    vec2 full = vec2(textureSize(DepthSampler, 0));
    vec2 halfSize = max(Near2.yz, vec2(1.0));
    return min(ivec2(floor((floor(gl_FragCoord.xy) + 0.5) * full / halfSize)), ivec2(full) - 1);
}

void main() {
    float depth = texelFetch(DepthSampler, sourcePixel(), 0).r;
    float z = Params.x > 0.5 ? depth : depth * 2.0 - 1.0;
    vec4 h = rayBase + z * rayDepth;
    vec3 rel = h.xyz / h.w;
    float dist = length(rel);
    vec3 dir = rel / max(dist, 1.0e-4);

    // Only the part of the ray inside the fog's height range is walked.
    float t = 0.0;
    float tEnd = min(dist, Params.y);
    if (abs(dir.y) > 1.0e-5) {
        float ta = Dens.y / dir.y;
        float tb = Dens.z / dir.y;
        t = max(t, min(ta, tb));
        tEnd = min(tEnd, max(ta, tb));
    } else if (Dens.y > 0.0 || Dens.z < 0.0) {
        discard;
    }

    if (tEnd <= t) {
        discard;
    }

    // Light: the sky all around plus the sun scattered forwards (Henyey-Greenstein, 1 when even).
    float g = Sun.w;
    float phase = (1.0 - g * g) / pow(max(1.0e-4, 1.0 + g * g - 2.0 * g * dot(dir, SunDir.xyz)), 1.5);
    vec3 light = min(Ambient.rgb + Sun.rgb * phase * 0.5, vec3(1.0));
    // Each voxel is lit by the face the ray entered through, as the clouds' faces: tops brightest.
    vec3 shadeEntered = vec3(0.88, dir.y < 0.0 ? 1.0 : 0.75, 0.88);
    vec3 safeDir = vec3(abs(dir.x) < 1.0e-6 ? 1.0e-6 : dir.x, abs(dir.y) < 1.0e-6 ? 1.0e-6 : dir.y, abs(dir.z) < 1.0e-6 ? 1.0e-6 : dir.z);
    vec3 invDir = 1.0 / safeDir;
    vec3 positive = step(0.0, safeDir);

    vec3 color = vec3(0.0);
    float transmittance = 1.0;
    float stopAt = exp(-Params.w);
    // The axis the ray entered the current voxel through; the first voxel counts as entered from the side.
    int axis = 0;
    for (int i = 0; i < MAX_STEPS && t < tEnd; i++) {
        int level = levelAt(t);
        float width = Grid.x * float(1 << level);
        vec3 size = vec3(width, Grid.y, width);
        vec3 p = Cam.xyz + dir * (t + 1.0e-3);
        vec3 cellF = floor(p / size);
        vec3 exits = ((cellF + positive) * size - Cam.xyz) * invDir;
        float tExit = min(exits.x, min(exits.y, exits.z));
        int nextAxis = exits.x <= exits.y && exits.x <= exits.z ? 0 : exits.y <= exits.z ? 1 : 2;
        float seg = min(tExit, tEnd) - t;
        float d = density(ivec3(cellF), width, level);
        if (d > 0.0) {
            // Fades in over the first blocks, so a voxel around the camera never fills the view.
            d *= smoothstep(0.0, 6.0, t);
            float a = 1.0 - exp(-d * max(seg, 0.0));
            color += transmittance * a * light * shadeEntered[axis];
            transmittance *= 1.0 - a;
            if (transmittance < stopAt) {
                break;
            }
        }

        axis = nextAxis;
        t = max(tExit, t + 1.0e-3);
    }

    float alpha = 1.0 - transmittance;
    if (alpha < 0.002) {
        discard;
    }

    // Never as opaque as the clouds: scale colour and coverage together (premultiplied).
    float scale = min(1.0, Params.z / alpha);
    fragColor = vec4(color * scale, alpha * scale);
}
