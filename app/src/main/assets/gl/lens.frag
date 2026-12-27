#version 300 es
// Поправка на линзы очков: они растягивают края, поэтому кадр заранее поджимается к центру каждой линзы
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uTex;
uniform vec2 uSize; // экран в точках
uniform float uGap; // расстояние между центрами линз в точках
uniform float uK;   // сила
void main() {
    vec2 p = uv * uSize;
    float side = p.x < uSize.x * 0.5 ? -1.0 : 1.0;
    vec2 c = vec2(uSize.x * 0.5 + side * uGap * 0.5, uSize.y * 0.5);
    vec2 d = p - c;
    float r = dot(d, d) / (uSize.y * uSize.y * 0.25);
    vec2 s = c + d * (1.0 + uK * r * (0.7 + 0.3 * r));
    bool out_ = (s.x - uSize.x * 0.5) * side < 0.0 || s.x < 0.0 || s.y < 0.0 || s.x > uSize.x || s.y > uSize.y;
    o = out_ ? vec4(0.0, 0.0, 0.0, 1.0) : vec4(texture(uTex, s / uSize).rgb, 1.0);
}
