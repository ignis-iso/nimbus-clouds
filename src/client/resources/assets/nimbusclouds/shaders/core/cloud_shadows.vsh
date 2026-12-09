#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// From the screen back into the world: a pixel at depth z (in clip space) is at
// (rayStart + rayStep * z) / w, relative to the camera. rayStart is linear across the screen,
// so the three corners of the full-screen triangle are enough.
layout(location = 0) out vec4 rayStart;
layout(location = 1) flat out vec4 rayStep;

void main() {
    vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 ndc = uv * 2.0 - 1.0;
    gl_Position = vec4(ndc, 0.0, 1.0);

    mat4 toWorld = inverse(ProjMat * ModelViewMat);
    rayStart = toWorld * vec4(ndc, 0.0, 1.0);
    rayStep = toWorld[2];
}
