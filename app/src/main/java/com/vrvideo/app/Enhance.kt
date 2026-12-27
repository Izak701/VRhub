package com.vrvideo.app

import android.content.res.AssetManager
import android.opengl.GLES30.*
import java.io.DataInputStream
import java.io.InputStream
import java.util.Locale

/**
 * Нейросеть «Улучшить картинку»: четыре свёртки 3×3 прямо на видеочипе. Возвращает чёткость,
 * потерянную при увеличении и сжатии, и убирает квадратики. Работает с яркостью, цвет не меняет.
 * Обучена в двух вариантах: x1 — кадр того же размера, x2 — кадр, увеличенный примерно вдвое.
 */
class Enhance(assets: AssetManager, private val w: Int, private val h: Int, double: Boolean) {
    private val steps = shaders(assets.open(if (double) "enhance_x2.bin" else "enhance_x1.bin")).map { Program(assets, it) }
    private val layers = List(2) { pair() }

    /** Кадр того же размера w×h, сюда рисуют то, что надо улучшить. */
    val source = newTarget(w, h)

    /** Восемь каналов — две текстуры, в которые шейдер пишет сразу. */
    private class Layer(val a: Tex, val b: Tex, val fbo: Int)

    private fun pair(): Layer {
        val a = newTex(w, h, GL_RGBA16F)
        val b = newTex(w, h, GL_RGBA16F)
        val f = IntArray(1)
        glGenFramebuffers(1, f, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, f[0])
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, a.id, 0)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT1, GL_TEXTURE_2D, b.id, 0)
        glDrawBuffers(2, intArrayOf(GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1), 0)
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "Видеочип не тянет улучшение картинки: выключите его" }
        return Layer(a, b, f[0])
    }

    /** Улучшить [source] и записать в fbo (0 — кодировщик). */
    fun run(fbo: Int) {
        val (p, q) = layers
        steps[0].draw(p.fbo, w, h, "uSrc" to source.tex)
        steps[1].draw(q.fbo, w, h, "uA" to p.a, "uB" to p.b)
        steps[2].draw(p.fbo, w, h, "uA" to q.a, "uB" to q.b)
        steps[3].draw(fbo, w, h, "uA" to p.a, "uB" to p.b, "uSrc" to source.tex)
    }

    companion object {
        private const val STRENGTH = 1.7f // правку сети усиливаем, иначе на глаз она слабая; больше — появляются ореолы

        /** Во сколько раз увеличить кадр: до 1080 точек по короткой стороне, но не больше чем вдвое. */
        fun scale(w: Int, h: Int) = (1080f / minOf(w, h)).coerceIn(1f, 2f)

        /** Веса → тексты шейдеров. */
        fun shaders(weights: InputStream): List<String> = DataInputStream(weights.buffered()).use { d ->
            fun read(n: Int) = FloatArray(n) { d.readFloat() }
            listOf(1 to 8, 8 to 8, 8 to 8, 8 to 1).map { (i, o) -> layer(i, o, read(i * o * 9), read(o)) }
        }

        private fun layer(cin: Int, cout: Int, w: FloatArray, bias: FloatArray): String {
            fun n(v: Float) = String.format(Locale.US, "%.6f", v)
            fun at(o: Int, i: Int, k: Int) = w[(o * cin + i) * 9 + k]
            val s = StringBuilder("#version 300 es\nprecision mediump float;\nprecision mediump sampler2D;\n")
            if (cin == 1 || cout == 1) s.append("uniform sampler2D uSrc;\n")
            if (cin > 1) s.append("uniform sampler2D uA;\nuniform sampler2D uB;\n")
            s.append("layout(location = 0) out vec4 o0;\n")
            if (cout > 1) s.append("layout(location = 1) out vec4 o1;\n")
            val size = if (cin == 1) "uSrc" else "uA"
            s.append("void main() {\n    ivec2 p = ivec2(gl_FragCoord.xy), m = textureSize($size, 0) - 1, q;\n")
            if (cout > 1) for (g in 0..1) s.append("    vec4 r$g = vec4(${(0..3).joinToString { n(bias[g * 4 + it]) }});\n")
            else s.append("    float r = ${n(bias[0])};\n")
            s.append(if (cin == 1) "    float t;\n" else "    vec4 t;\n")
            for (k in 0 until 9) {
                // веса считались для кадра сверху вниз, а в OpenGL строки идут снизу вверх
                s.append("    q = clamp(p + ivec2(${k % 3 - 1}, ${1 - k / 3}), ivec2(0), m);\n")
                if (cin == 1) {
                    s.append("    t = dot(texelFetch(uSrc, q, 0).rgb, vec3(0.299, 0.587, 0.114));\n")
                    for (g in 0..1) s.append("    r$g += vec4(${(0..3).joinToString { n(at(g * 4 + it, 0, k)) }}) * t;\n")
                } else for (b in 0..1) {
                    s.append("    t = texelFetch(${"uA uB".split(" ")[b]}, q, 0);\n")
                    if (cout == 1) s.append("    r += dot(vec4(${(0..3).joinToString { n(at(0, b * 4 + it, k)) }}), t);\n")
                    else for (g in 0..1) s.append("    r$g += mat4(${(0..15).joinToString { n(at(g * 4 + it % 4, b * 4 + it / 4, k)) }}) * t;\n")
                }
            }
            if (cout > 1) s.append("    o0 = max(r0, 0.0);\n    o1 = max(r1, 0.0);\n}\n")
            else s.append("    o0 = vec4(clamp(texelFetch(uSrc, p, 0).rgb + r * ${n(STRENGTH)}, 0.0, 1.0), 1.0);\n}\n")
            return s.toString()
        }
    }
}
