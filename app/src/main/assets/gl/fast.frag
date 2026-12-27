#version 300 es
// «Быстро»: условная глубина без нейросети. 1 — близко, 0 — далеко.
// Низ кадра и центр ближе; тёплые и насыщенные участки чуть ближе холодных и бледных.
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uThumb;
void main() {
    float cue = 0.0, w = 0.0;
    for (int y = -3; y <= 3; y++) for (int x = -3; x <= 3; x++) {
        vec3 c = texture(uThumb, uv + vec2(float(x), float(y)) * 0.022).rgb;
        float mx = max(c.r, max(c.g, c.b)), mn = min(c.r, min(c.g, c.b));
        float g = exp(-float(x * x + y * y) / 9.0);
        cue += g * clamp(0.45 + 0.6 * (c.r - c.b) + 0.25 * (mx - mn), 0.0, 1.0);
        w += g;
    }
    cue /= w;
    float ground = smoothstep(0.0, 1.0, 1.0 - uv.y);
    vec2 c = (uv - vec2(0.5, 0.45)) * vec2(1.7, 1.3);
    float centre = exp(-dot(c, c) * 2.0);
    o = vec4(clamp(0.5 * ground + 0.27 * centre + 0.33 * cue - 0.02, 0.0, 1.0));
}
