#version 300 es
// Глубина кадра между двумя опорными: соседние точки похожего цвета весят больше,
// поэтому края предметов остаются на месте, даже если предмет сдвинулся
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uSrc;
uniform sampler2D uThumbA; // опорный кадр до и его глубина
uniform sampler2D uDepthA;
uniform sampler2D uThumbB; // опорный кадр после
uniform sampler2D uDepthB;
uniform float uMix;        // 0 — совпадает с A, 1 — с B
uniform vec2 uCell;
void main() {
    vec3 c0 = texture(uSrc, uv).rgb;
    float s = 0.0, w = 0.0;
    for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
        vec2 p = uv + vec2(float(x), float(y)) * uCell;
        float g = -float(x * x + y * y) / 4.0;
        vec3 d = texture(uThumbA, p).rgb - c0;
        float k = (1.0 - uMix) * (exp(g - dot(d, d) * 60.0) + 1e-5);
        s += k * texture(uDepthA, p).r;
        w += k;
        if (uMix > 0.0) {
            d = texture(uThumbB, p).rgb - c0;
            k = uMix * (exp(g - dot(d, d) * 60.0) + 1e-5);
            s += k * texture(uDepthB, p).r;
            w += k;
        }
    }
    o = vec4(s / w);
}
