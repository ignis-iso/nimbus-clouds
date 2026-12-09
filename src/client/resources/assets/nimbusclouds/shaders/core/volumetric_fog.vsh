#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// A triangle over the whole screen. Each corner also carries the camera-relative position that
// unprojects to it at depth 0; with rayDepth (the change per unit of depth) the fragment shader
// rebuilds the position of the scene behind any pixel from the depth buffer, exactly.
layout(location = 0) out vec2 texCoord;
layout(location = 1) out vec4 rayBase;
layout(location = 2) flat out vec4 rayDepth;

void main() {
    vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 ndc = uv * 2.0 - 1.0;
    gl_Position = vec4(ndc, 0.0, 1.0);
    texCoord = uv;
    mat4 unproject = inverse(ProjMat * ModelViewMat);
    rayBase = unproject * vec4(ndc, 0.0, 1.0);
    rayDepth = unproject[2];
}
