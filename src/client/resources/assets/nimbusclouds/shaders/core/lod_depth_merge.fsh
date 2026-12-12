#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>

// Voxy's distant terrain, drawn by a shader pack with a depth of Voxy's own, written into the game's
// depth (see LodDepthMerge): each pixel's depth taken back to a point in view space with Voxy's
// projection, then forward with the game's. The depth test keeps whichever is closer.
layout(std140) uniform LodDepthInfo {
    mat4 LodInverse;  // inverse of Voxy's projection
    vec4 Mode;        // x: 1 if Voxy's depth runs 0..1 in clip space, y: its depth where nothing was drawn, z: 1 if the game's runs 0..1
    vec4 Screen;      // xy: size of the game's target
};

uniform sampler2D LodDepth;

layout(location = 0) out vec4 fragColor;

void main() {
    // The game's target and Voxy's may differ in size (a pack's render scale): go by the screen fraction.
    vec2 uv = gl_FragCoord.xy / Screen.xy;
    vec2 size = vec2(textureSize(LodDepth, 0));
    float depth = texelFetch(LodDepth, ivec2(min(uv * size, size - 1.0)), 0).r;
    if (abs(depth - Mode.y) < 1.0e-7) {
        discard;
    }

    vec4 view = LodInverse * vec4(uv * 2.0 - 1.0, Mode.x > 0.5 ? depth : depth * 2.0 - 1.0, 1.0);
    vec4 clip = ProjMat * vec4(view.xyz / view.w, 1.0);
    float z = clip.z / clip.w;
    gl_FragDepth = clamp(Mode.z > 0.5 ? z : z * 0.5 + 0.5, 0.0, 1.0);
    fragColor = vec4(0.0);
}
