package com.vrvideo.app

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Понимает тип видео по самой картинке, без названия и меток.
 * 1. Ищет вторую такую же картинку рядом или снизу: сравнивает кадр по кусочкам, с учётом сдвига между глазами.
 * 2. Проекцию по одному глазу узнаёт нейросеть [ScanNet].
 */
object Scan {
    const val N = 320 // кадр сжат в квадрат N×N, серый

    private const val LOST = Int.MIN_VALUE

    /** Доля кусочков первого глаза, которые нашлись у второго и сдвинуты так же, как соседние; -1 — кадр слишком пустой. */
    fun twins(f: IntArray, l: Layout): Float {
        val w = if (l == Layout.SBS) N / 2 else N
        val h = if (l == Layout.SBS) N else N / 2
        val shift = if (l == Layout.SBS) N / 2 else N / 2 * N
        val bw = if (l == Layout.SBS) 14 else 28
        val bh = if (l == Layout.SBS) 28 else 14
        val reach = w / 4 // предел сдвига между глазами
        val cols = (w - bw) / bw + 1
        val shifts = IntArray(cols * ((h - bh) / bh + 1)) { LOST }
        var all = 0
        for (by in 0..h - bh step bh) for (bx in 0..w - bw step bw) {
            var sa = 0; var aa = 0
            for (y in by until by + bh) for (x in bx until bx + bw) { val v = f[y * N + x]; sa += v; aa += v * v }
            val n = bw * bh
            val va = aa - sa.toFloat() * sa / n
            if (va < n * 40f) continue // ровный участок ничего не доказывает
            all++
            var best = 0f
            var at = 0
            for (dy in -2..2 step 2) for (dx in -reach..reach) {
                val x0 = bx + dx
                val y0 = by + dy
                if (x0 < 0 || x0 + bw > w || y0 < 0 || y0 + bh > h) continue
                var sb = 0; var bb = 0; var ab = 0
                for (y in 0 until bh) {
                    var p = (by + y) * N + bx
                    var q = (y0 + y) * N + x0 + shift
                    repeat(bw) { val b = f[q++]; sb += b; bb += b * b; ab += f[p++] * b }
                }
                val vb = bb - sb.toFloat() * sb / n
                if (vb > n * 10f) ((ab - sa.toFloat() * sb / n) / sqrt(va * vb)).let { if (it > best) { best = it; at = dx } }
            }
            if (best > 0.8f) shifts[by / bh * cols + bx / bw] = at
        }
        // случайное совпадение выдаёт себя: у соседних кусочков оно в разные стороны
        val near = maxOf(3, w / 40)
        val ok = shifts.indices.count { i ->
            shifts[i] != LOST && listOf(if (i % cols > 0) i - 1 else -1, if (i % cols < cols - 1) i + 1 else -1, i - cols, i + cols)
                .count { it in shifts.indices && shifts[it] != LOST && abs(shifts[it] - shifts[i]) <= near } >= 2
        }
        return if (all < 8) -1f else ok.toFloat() / all
    }

    /** Точка кадра (0..1, сверху вниз) для направления в кубической развёртке EAC: x вправо, y вниз, z вперёд. */
    fun cube(x: Float, y: Float, z: Float): Pair<Float, Float> {
        val side = maxOf(abs(x), abs(z))
        val (cell, u, v) = when {
            y > side -> Triple(3, -z / y, -x / y)    // пол
            -y > side -> Triple(5, -z / y, x / y)    // потолок
            z >= abs(x) -> Triple(1, x / z, y / z)
            -z > abs(x) -> Triple(4, y / z, x / z)
            x > 0 -> Triple(2, -z / x, y / x)
            else -> Triple(0, -z / x, -y / x)
        }
        fun even(t: Float) = atan(t) * 2 / Math.PI.toFloat() + 0.5f // углы на грани распределены равномерно
        return (cell % 3 + even(u)) / 3 to (cell / 3 + even(v)) / 2
    }

    /** Кубическая развёртка: верхний ряд граней не стыкуется с нижним, зато дальние края сходятся по сфере. */
    fun looksCube(f: IntArray): Boolean {
        val rows = IntArray(N - 1) { y -> (0 until N).sumOf { abs(f[y * N + it] - f[(y + 1) * N + it]) } }
        val jump = maxOf(rows[N / 2 - 1], rows[N / 2], rows[N / 2 - 2])
        val usual = rows.sorted()[N / 2]
        if (jump < usual * 2.2f || jump < N * 6) return false
        fun at(lon: Double, lat: Double): Int {
            val a = Math.toRadians(lon); val b = Math.toRadians(lat)
            val (u, v) = cube((sin(a) * cos(b)).toFloat(), -sin(b).toFloat(), (cos(a) * cos(b)).toFloat())
            return f[(v * N).toInt().coerceIn(0, N - 1) * N + (u * N).toInt().coerceIn(0, N - 1)]
        }
        var seam = 0
        var other = 0
        for (t in -30..30 step 2) for (s in listOf(-1, 1)) {
            val lat = t.toDouble()
            seam += abs(at(s * 133.5, lat) - at(s * 136.5, lat))
            other += abs(at(s * 133.5, lat) - at(s * 136.5, -lat)) + abs(at(s * 133.5, lat) - at(-s * 136.5, lat))
        }
        return seam < other / 2 * 0.6f
    }

    /** Один глаз, ужатый до входа нейросети; partW и partH — какую часть взять из середины. */
    fun eye(f: IntArray, l: Layout, partW: Float = 1f, partH: Float = 1f): FloatArray {
        val w = if (l == Layout.SBS) N / 2 else N
        val h = if (l == Layout.OU) N / 2 else N
        val s = ScanNet.SIZE
        return FloatArray(s * s) { i ->
            // среднее по площади, края учитываются долями
            val x0 = w * (1 - partW) / 2 + i % s * w * partW / s
            val y0 = h * (1 - partH) / 2 + i / s * h * partH / s
            val x1 = x0 + w * partW / s
            val y1 = y0 + h * partH / s
            var sum = 0f
            var area = 0f
            var y = y0.toInt()
            while (y < y1 && y < h) {
                val ky = minOf(y1, y + 1f) - maxOf(y0, y.toFloat())
                var x = x0.toInt()
                while (x < x1 && x < w) {
                    val k = ky * (minOf(x1, x + 1f) - maxOf(x0, x.toFloat()))
                    sum += f[y * N + x] * k
                    area += k
                    x++
                }
                y++
            }
            sum / area
        }
    }
}

/**
 * Маленькая нейросеть: по картинке одного глаза отличает плоский кадр, 180°, 360° и «рыбий глаз»
 * (порядок как в [Proj]). Обучена на обычных фото и панорамах; веса — в assets/scan.bin.
 * С весами assets/squeeze.bin и тремя ответами говорит, сжат ли кадр: нет, по ширине, по высоте.
 */
class ScanNet(weights: InputStream, private val answers: Int = 4) {
    companion object {
        const val SIZE = 128
        private val CH = intArrayOf(1, 16, 24, 32, 48, 64)
    }

    private val data = DataInputStream(BufferedInputStream(weights))
    private fun read(n: Int) = FloatArray(n) { data.readFloat() }
    private val conv = Array(5) { read(CH[it] * CH[it + 1] * 9) to read(CH[it + 1]) }
    private val last = read(answers * 64 * 16) to read(answers)
    init { data.close() }

    /** @return вероятности ответов */
    fun classify(gray: FloatArray): FloatArray {
        val mean = gray.average().toFloat()
        val dev = sqrt(gray.sumOf { ((it - mean) * (it - mean)).toDouble() } / (gray.size - 1)).toFloat() + 8
        var x = FloatArray(gray.size) { (gray[it] - mean) / dev }
        var n = SIZE
        for (i in 0 until 5) { x = layer(x, n, CH[i], CH[i + 1], conv[i].first, conv[i].second); n /= 2 }
        val o = FloatArray(answers) { k -> var s = last.second[k]; for (i in x.indices) s += x[i] * last.first[k * x.size + i]; s }
        val top = o.max()
        val e = FloatArray(answers) { exp(o[it] - top) }
        val sum = e.sum()
        return FloatArray(answers) { e[it] / sum }
    }

    /** Свёртка 3×3 с шагом 2 и ReLU. */
    private fun layer(x: FloatArray, n: Int, cin: Int, cout: Int, w: FloatArray, bias: FloatArray): FloatArray {
        val m = n / 2
        val o = FloatArray(cout * m * m)
        for (c in 0 until cout) for (y in 0 until m) for (xx in 0 until m) {
            var s = bias[c]
            for (ky in 0..2) {
                val sy = y * 2 + ky - 1
                if (sy < 0 || sy >= n) continue
                for (kx in 0..2) {
                    val sx = xx * 2 + kx - 1
                    if (sx < 0 || sx >= n) continue
                    var wi = c * cin * 9 + ky * 3 + kx
                    var p = sy * n + sx
                    for (ci in 0 until cin) { s += w[wi] * x[p]; wi += 9; p += n * n }
                }
            }
            if (s > 0) o[c * m * m + y * m + xx] = s
        }
        return o
    }
}
