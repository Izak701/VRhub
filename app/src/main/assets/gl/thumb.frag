#version 300 es
// Уменьшенная копия с усреднением 4×4 — вход для оценки глубины
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uSrc;
uniform vec2 uCell; // размер одного пикселя результата в uv
void main() {
    vec3 s = vec3(0.0);
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++)
        s += texture(uSrc, uv + (vec2(float(x), float(y)) - 1.5) * 0.25 * uCell).rgb;
    o = vec4(s / 16.0, 1.0);
}
