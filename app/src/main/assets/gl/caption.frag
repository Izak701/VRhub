#version 300 es
// Строка субтитров поверх кадра; в картинке строки идут сверху вниз
precision highp float;
in vec2 uv;
out vec4 o;
uniform sampler2D uTex;
void main() { o = texture(uTex, vec2(uv.x, 1.0 - uv.y)); }
