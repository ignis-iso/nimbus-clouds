#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// Face layout, 8 signed bytes per face (see CloudMesher):
//   0-1: x (int16)   2-3: z (int16)   4: y | inside << 6   5: dir | storm << 3
//   6: ao (0..8) | skyOcclusion << 4 (0..15)   7: sunlight (0..15)
layout(std140) uniform CloudInfo {
    vec4 CloudColor;   // vanilla cloud colour (time of day, rain): overall brightness
    vec4 CloudOffset;  // xyz: mesh origin relative to the camera, w: opacity
    vec4 CellSize;     // xyz: voxel size in blocks, w: layer count
    vec4 LightDir;     // xyz: direction to the sun (or moon), w: strength
    vec4 SunsetColor;  // rgb: sunrise/sunset colour, w: amount
    vec4 SkyTint;      // rgb: hue of the sky, colours the shaded parts, w: mesh radius in blocks
    ivec4 FlowGrid;    // local wind grid: x origin (cells), y spacing (cells), z nodes per side (0 = none), w byte offset
    vec4 FlowTime;     // x: seconds since the mesh was built, yz: wind offset at the camera (for inside faces), w: how much the camera is inside a cloud (0..1)
    vec4 LayerStyle;   // x: iridescence (nacreous clouds), y: soft shading (thin clouds lit through), z: range of the detailed low clouds, w: 0 low clouds, 1 distant low clouds, 2 upper levels
};

uniform isamplerBuffer CloudFaces;

layout(location = 0) out float vertexDistance;
layout(location = 1) out vec4 vertexColor;
layout(location = 2) out float vertexFade;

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

int fetchByte(int index) {
    return texelFetch(CloudFaces, index).r;
}

float hash(ivec3 p) {
    int h = p.x * 374761393 + p.y * 668265263 + p.z * 2147483647;
    h = (h ^ (h >> 13)) * 1274126177;
    return float(h & 1023) / 1023.0;
}

// Local wind at a column, in blocks per second (bilinear between the grid nodes).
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

void main() {
    int quadVertex = gl_VertexIndex % 4;
    int base = (gl_VertexIndex / 4) * 8;

    int cellX = (fetchByte(base) & 255) | (fetchByte(base + 1) << 8);
    int cellZ = (fetchByte(base + 2) & 255) | (fetchByte(base + 3) << 8);
    int yAndInside = fetchByte(base + 4);
    int dirAndStorm = fetchByte(base + 5);
    int occlusion = fetchByte(base + 6);
    int sunByte = fetchByte(base + 7);

    int cellY = yAndInside & 63;
    bool inside = (yAndInside & 64) != 0;
    int direction = dirAndStorm & 7;
    float storm = float((dirAndStorm >> 3) & 3) / 3.0;
    float ao = float(occlusion & 15) / 8.0;
    float skyOcclusion = float((occlusion >> 4) & 15) / 15.0;
    // Thin high clouds let the light through: their self-shadowing is mostly washed out.
    float sunVisible = mix(float(sunByte & 15) / 15.0, 1.0, LayerStyle.y);

    vec3 faceCorner = corner(direction * 4 + (inside ? 3 - quadVertex : quadVertex));
    vec3 pos = (faceCorner + vec3(cellX, cellY, cellZ)) * CellSize.xyz + CloudOffset.xyz;
    // Whole columns move together (sampled at the column centre), so voxels never tear apart.
    pos.xz += inside ? FlowTime.yz : flowAt(vec2(cellX, cellZ) + 0.5) * FlowTime.x;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);
    vertexDistance = fog_spherical_distance(pos);
    // Keep clouds crisp most of the way out, then fade them into the sky before the mesh ends.
    // Distant and upper clouds reach past the vanilla cloud range, unless fog closes in (water, blindness).
    float horizontal = length(pos.xz);
    bool ownRange = LayerStyle.w > 0.5 && FogCloudsEnd >= LayerStyle.z * 0.95;
    float fadeEnd = ownRange ? SkyTint.w : min(FogCloudsEnd, SkyTint.w);
    vertexFade = 1.0 - smoothstep(fadeEnd * 0.6, fadeEnd, horizontal);
    if (LayerStyle.w > 0.5 && LayerStyle.w < 1.5) {
        // The distant mesh fades in exactly where the detailed one fades out.
        vertexFade *= smoothstep(LayerStyle.z * 0.6, LayerStyle.z, horizontal);
    }

    vec3 normal = inside ? -normals[direction] : normals[direction];

    // Shaded parts take the colour of the sky; hollows and the depths of big towers are deeper.
    float ambientLight = skyView[direction] * (1.0 - 0.30 * ao) * (1.0 - 0.28 * skyOcclusion);
    vec3 shadow = mix(vec3(1.0), SkyTint.rgb, 0.85) * mix(0.70, 0.97, ambientLight);
    shadow = mix(shadow, mix(vec3(0.94), SkyTint.rgb, 0.35), LayerStyle.y * 0.6);

    // Direct light: wrapped so faces beside the light still catch some, blocked by cloud in the way.
    float facing = clamp(dot(normal, LightDir.xyz) * 0.65 + 0.35, 0.0, 1.0);
    float direct = facing * sunVisible * LightDir.w;
    vec3 lightColor = mix(vec3(1.0, 0.99, 0.96), SunsetColor.rgb * 1.35, clamp(SunsetColor.w * 1.2, 0.0, 1.0));
    vec3 color = mix(shadow, lightColor, direct);

    // At sunrise and sunset the whole cloud picks up some of the glow.
    // High thin clouds still catch the sun after it has set below: they glow much more.
    float glow = 0.35 + 0.45 * LayerStyle.y;
    color = mix(color, color * mix(vec3(1.0), SunsetColor.rgb * 1.2, glow), SunsetColor.w);

    // A touch of per-voxel variation, like the uneven surface of a real cloud.
    color *= 0.98 + 0.04 * hash(ivec3(cellX, cellY, cellZ) * 7 + ivec3(direction));

    color *= mix(vec3(1.0), vec3(0.40, 0.42, 0.48), storm);

    float alpha = clamp(CloudColor.a * 1.3, 0.0, 1.0) * CloudOffset.w;

    // Nacreous clouds: pastel rainbow bands, faint by day, glowing around sunrise and sunset.
    if (LayerStyle.x > 0.0) {
        float twilight = clamp(SunsetColor.w * 1.6, 0.0, 1.0);
        float hue = fract(length(pos.xz) / 1400.0 + float(cellX) * 0.004 + float(cellZ) * 0.003);
        vec3 rainbow = 0.62 + 0.38 * cos(6.28318 * (hue + vec3(0.0, 0.33, 0.67)));
        color = mix(color, rainbow * mix(0.95, 1.25, twilight), LayerStyle.x * (0.35 + 0.5 * twilight));
        alpha *= mix(1.0, 0.55 + 0.9 * twilight, LayerStyle.x);
    }
    // Inside a cloud the nearby voxels become thin mist, so the player can still see where they go.
    float near = mix(0.12, 1.0, smoothstep(6.0, 48.0, length(pos)));
    alpha *= mix(1.0, near, FlowTime.w);
    // Vanilla's cloud colour darkens at dusk; the upper levels are still in sunlight then.
    vec3 dayLight = mix(CloudColor.rgb, max(CloudColor.rgb, vec3(0.9)), LayerStyle.y * clamp(SunsetColor.w * 1.5, 0.0, 1.0));
    vertexColor = vec4(clamp(color * dayLight, 0.0, 1.0), alpha);
}
