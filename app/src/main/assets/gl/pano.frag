#version 300 es
//EXT
// Панорама 180°/360° (равнопромежуточная или «рыбий глаз») → обычный плоский кадр: «камера» внутри сферы
precision highp float;
in vec2 uv;
out vec4 o;
uniform SAMPLER uTex;
uniform mat4 uSt;
uniform int uRot;
uniform vec4 uCrop;  // область левого глаза: смещение xy, размер zw
uniform vec2 uHalf;  // полпикселя исходника, чтобы не зацепить кадр второго глаза
uniform vec2 uTan;   // тангенсы половины угла обзора по горизонтали и вертикали
uniform mat3 uTurn;  // куда повёрнута камера
uniform float uSpan; // охват панорамы по горизонтали, радианы
uniform bool uFish;  // круглая картинка «рыбьего глаза»
uniform bool uCube;  // кубическая развёртка EAC: 3×2 грани
#ifdef DEEP
uniform sampler2D uDepth; // глубина всей панорамы: 3D делается на лету
uniform float uShift;     // наибольший поворот луча одного глаза, радианы; у левого меньше нуля
uniform float uPlane;     // глубина, которая остаётся «на экране»
#endif
const float PI = 3.14159265;
// луч → место на кадре панорамы; меньше нуля — за краем
vec2 place(vec3 d) {
    vec2 e;
    if (uFish) {
        float l = length(d.xy);
        float r = atan(l, d.z) / uSpan;
        if (r > 0.5) return vec2(-1.0);
        e = 0.5 + (l > 0.0 ? d.xy / l * r : vec2(0.0));
    } else if (uCube) {
        float a = max(abs(d.x), abs(d.z)), y = -d.y; // как Scan.cube, y вниз
        vec3 t; // номер грани и место на ней -1..1
        if (y > a) t = vec3(3.0, -d.z / y, -d.x / y);
        else if (-y > a) t = vec3(5.0, -d.z / y, d.x / y);
        else if (d.z >= abs(d.x)) t = vec3(1.0, d.x / d.z, y / d.z);
        else if (-d.z > abs(d.x)) t = vec3(4.0, y / d.z, d.x / d.z);
        else if (d.x > 0.0) t = vec3(2.0, -d.z / d.x, y / d.x);
        else t = vec3(0.0, -d.z / d.x, -y / d.x);
        vec2 q = clamp(atan(t.yz) * 2.0 / PI + 0.5, uHalf * 3.0, 1.0 - uHalf * 3.0); // не цеплять соседнюю грань
        e = (vec2(mod(t.x, 3.0), floor(t.x / 3.0)) + q) / vec2(3.0, 2.0);
        e.y = 1.0 - e.y;
    } else {
        e = vec2(atan(d.x, d.z) / uSpan + 0.5, asin(clamp(d.y, -1.0, 1.0)) / PI + 0.5);
    }
    return e;
}
#ifdef DEEP
vec3 aside(vec3 d, float a) { return vec3(cos(a) * d.x + sin(a) * d.z, d.y, cos(a) * d.z - sin(a) * d.x); }
#endif
void main() {
    vec3 d = uTurn * normalize(vec3((uv * 2.0 - 1.0) * uTan, 1.0));
#ifdef DEEP
    // как в stereo.frag: от ближней глубины к дальней до первой поверхности, только сдвиг — это поворот луча
    float z = 1.0, prevZ = 1.0, prevGap = 0.0;
    for (int i = 0; i <= 12; i++) {
        z = 1.0 - float(i) / 12.0;
        float gap = z - texture(uDepth, clamp(place(aside(d, (z - uPlane) * uShift)), 0.0, 1.0)).r;
        if (gap <= 0.0) {
            if (i > 0) z = mix(prevZ, z, prevGap / (prevGap - gap));
            break;
        }
        prevZ = z;
        prevGap = gap;
    }
    d = aside(d, (z - uPlane) * uShift);
#endif
    vec2 e = place(d);
    if (e.x < 0.0 || e.x > 1.0) { o = vec4(0.0, 0.0, 0.0, 1.0); return; } // за краем 180°
    vec2 p = clamp(uCrop.xy + e * uCrop.zw, uCrop.xy + uHalf, uCrop.xy + uCrop.zw - uHalf);
    if (uRot == 90) p = vec2(1.0 - p.y, p.x);
    else if (uRot == 180) p = 1.0 - p;
    else if (uRot == 270) p = vec2(p.y, 1.0 - p.x);
    o = vec4(texture(uTex, (uSt * vec4(p, 0.0, 1.0)).xy).rgb, 1.0);
}
