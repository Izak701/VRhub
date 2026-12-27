#version 300 es
//EXT
// Кадр видео (или картинка) → ровный кадр: поворот, вырез одного глаза
precision highp float;
in vec2 uv;
out vec4 o;
uniform SAMPLER uTex;
uniform mat4 uSt;
uniform int uRot;
uniform vec4 uCrop; // смещение xy, размер zw
uniform float uLens; // выпрямление: угол на половину короткой стороны, радианы; 0 — не трогать
uniform vec2 uSide;  // стороны кадра относительно короткой
void main() {
    vec2 e = uv;
    if (uLens > 0.0) {
        // середины длинных сторон остаются на месте, остальное чуть обрезается — чёрных углов не бывает
        vec2 q = (uv * 2.0 - 1.0) * uSide;
        float r = max(length(q), 1e-4);
        e = q * (atan(r * tan(uLens)) / uLens / r) / uSide * 0.5 + 0.5;
    }
    vec2 p = uCrop.xy + e * uCrop.zw;
    if (uRot == 90) p = vec2(1.0 - p.y, p.x);
    else if (uRot == 180) p = 1.0 - p;
    else if (uRot == 270) p = vec2(p.y, 1.0 - p.x);
    o = vec4(texture(uTex, (uSt * vec4(p, 0.0, 1.0)).xy).rgb, 1.0);
}
