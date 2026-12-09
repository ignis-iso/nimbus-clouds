#version 330
#extension GL_ARB_separate_shader_objects : require

// The sky of a shader pack's finished frame, region by region (see SkyProbe): each texel of the
// 16 x 9 grid averages the pixels of its part of the screen where nothing was drawn (the depth is
// still the cleared one), alpha = how much of the part is sky. The top row is left for the summary.

uniform sampler2D ProbeColor;
uniform sampler2D ProbeDepth;

layout(location = 0) out vec4 fragColor;

const ivec2 CELLS = ivec2(16, 9);
const int SAMPLES = 8;

void main() {
    ivec2 cell = ivec2(gl_FragCoord.xy);
    if (cell.y >= CELLS.y) {
        fragColor = vec4(0.0);
        return;
    }

    vec2 colorSize = vec2(textureSize(ProbeColor, 0));
    vec2 depthSize = vec2(textureSize(ProbeDepth, 0));
    vec3 sum = vec3(0.0);
    float count = 0.0;
    for (int j = 0; j < SAMPLES; j++) {
        for (int i = 0; i < SAMPLES; i++) {
            vec2 uv = (vec2(cell) + (vec2(i, j) + 0.5) / float(SAMPLES)) / vec2(CELLS);
            float depth = texelFetch(ProbeDepth, ivec2(uv * depthSize), 0).r;
            // Cleared depth: 0 with reversed depth, 1 without. Terrain never gets this close to either.
            if (depth <= 1.0e-6 || depth >= 0.999999) {
                sum += texelFetch(ProbeColor, ivec2(uv * colorSize), 0).rgb;
                count += 1.0;
            }
        }
    }

    fragColor = count > 0.0 ? vec4(sum / count, count / float(SAMPLES * SAMPLES)) : vec4(0.0);
}
