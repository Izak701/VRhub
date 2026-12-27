#version 300 es
// Кадр + глубина → два ракурса рядом: слева левый глаз, справа правый
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uSrc;
uniform sampler2D uDepth;
uniform float uShift; // наибольший сдвиг одного глаза, доля ширины кадра
uniform float uPlane; // глубина, которая остаётся «на экране»
const int N = 16;
void main() {
    bool left = uv.x < 0.5;
    vec2 p = vec2(left ? uv.x * 2.0 : uv.x * 2.0 - 1.0, uv.y);
    float dir = left ? -1.0 : 1.0;
    // идём от самой близкой глубины к дальней до первого попадания в поверхность
    float d = 1.0, prevD = 1.0, prevGap = 0.0;
    for (int i = 0; i <= N; i++) {
        d = 1.0 - float(i) / float(N);
        float h = texture(uDepth, vec2(p.x + dir * (d - uPlane) * uShift, p.y)).r;
        float gap = d - h;
        if (gap <= 0.0) {
            if (i > 0) d = mix(prevD, d, prevGap / (prevGap - gap));
            break;
        }
        prevD = d;
        prevGap = gap;
    }
    o = vec4(texture(uSrc, vec2(p.x + dir * (d - uPlane) * uShift, p.y)).rgb, 1.0);
}
