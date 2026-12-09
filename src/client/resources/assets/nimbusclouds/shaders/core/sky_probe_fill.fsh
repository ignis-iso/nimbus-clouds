#version 330
#extension GL_ARB_separate_shader_objects : require

// Fills the holes of the sky probe (parts of the screen covered by terrain) from the sky nearby,
// and writes the summary row: x 0 the whole sky, 1 its upper half, 2 its lower half (the horizon,
// when looking ahead). Alpha: 1 once there is enough sky on screen to trust, 0 with none at all.

uniform sampler2D ProbeRaw;

layout(location = 0) out vec4 fragColor;

const ivec2 CELLS = ivec2(16, 9);

void main() {
    ivec2 cell = ivec2(gl_FragCoord.xy);
    vec3 sum = vec3(0.0);
    float weight = 0.0;
    float sky = 0.0;
    for (int j = 0; j < CELLS.y; j++) {
        for (int i = 0; i < CELLS.x; i++) {
            vec4 raw = texelFetch(ProbeRaw, ivec2(i, j), 0);
            float w;
            if (cell.y < CELLS.y) {
                vec2 d = vec2(i, j) - vec2(cell);
                w = exp(-dot(d, d) / 8.0) + 0.002;
            } else if (cell.x == 1) {
                w = j * 2 >= CELLS.y ? 1.0 : 0.02;
            } else if (cell.x == 2) {
                w = j * 2 < CELLS.y ? 1.0 : 0.02;
            } else {
                w = 1.0;
            }

            sum += raw.rgb * raw.a * w;
            weight += raw.a * w;
            sky += raw.a;
        }
    }

    fragColor = weight > 0.0 ? vec4(sum / weight, clamp(sky * 0.5, 0.0, 1.0)) : vec4(0.0);
}
