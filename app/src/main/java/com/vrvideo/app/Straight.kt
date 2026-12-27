package com.vrvideo.app

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Подбирает, насколько выгнут кадр. Объектив описан одним числом: какой угол в градусах приходится
 * на половину короткой стороны кадра (у «рыбьего глаза» — на радиус круга).
 * Перебираем углы и берём тот, при котором контуры лучше всего складываются в прямые линии.
 */
object Straight {
    class Gray(val px: IntArray, val w: Int, val h: Int)

    /** @return угол или null, если прямых линий мало и подбор ненадёжен */
    fun guess(frames: List<Gray>, fish: Boolean): Float? {
        val angles = if (fish) List(17) { 75f + it * 2.5f } else List(25) { it * 2.5f }
        val reach = 72f / angles.last() // дальше от центра прямая проекция слишком растягивает точки
        val lines = frames.flatMap { contours(it, reach) }
        if (lines.sumOf { it.size / 2 } < 400) return null
        val s = FloatArray(angles.size) { i -> lines.sumOf { straightness(it, angles[i]) }.toFloat() }
        val i = s.indices.maxBy { s[it] }
        // доля контуров, ставших прямыми: у листвы и лиц она мала при любом угле
        val share = s[i] / lines.sumOf { (it.size / 2).let { n -> n * sqrt(n.toDouble()) } }
        if (share < 0.34 || s[i] < s.average() * MIN_GAIN) return null
        if (!fish && s[i] < s[0] * 1.04f) return 0f // и так ровно
        if (i == 0 || i == angles.size - 1) return angles[i]
        val bend = s[i - 1] - 2 * s[i] + s[i + 1]
        return if (bend == 0f) angles[i] else angles[i] + (s[i - 1] - s[i + 1]) / (2 * bend) * 2.5f
    }

    private const val MIN_GAIN = 1.07
    private const val MIN_LENGTH = 30

    /** Длинные плавные контуры: x, y от центра в половинах короткой стороны. */
    private fun contours(f: Gray, reach: Float): List<FloatArray> {
        val w = f.w
        val h = f.h
        val half = minOf(w, h) / 2f
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        val m = FloatArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            fun p(d: Int) = f.px[i + d]
            val a = (p(1 - w) + 2 * p(1) + p(1 + w) - p(-1 - w) - 2 * p(-1) - p(-1 + w)).toFloat()
            val b = (p(w - 1) + 2 * p(w) + p(w + 1) - p(-w - 1) - 2 * p(-w) - p(1 - w)).toFloat()
            m[i] = hypot(a, b)
            if (m[i] > 0) { gx[i] = a / m[i]; gy[i] = b / m[i] }
        }
        val ex = FloatArray(w * h)
        val ey = FloatArray(w * h)
        val free = BooleanArray(w * h)
        val seeds = ArrayList<Int>()
        for (y in 3 until h - 3) for (x in 3 until w - 3) {
            val i = y * w + x
            if (m[i] < 70f) continue
            // оставляем только гребень контура и уточняем его положение
            val dx = if (abs(gx[i]) > 0.383f) (if (gx[i] > 0) 1 else -1) else 0
            val dy = if (abs(gy[i]) > 0.383f) (if (gy[i] > 0) 1 else -1) else 0
            val a = m[i - dy * w - dx]
            val b = m[i + dy * w + dx]
            if (m[i] < a || m[i] <= b) continue
            val t = (a - b) / (2 * (a - 2 * m[i] + b))
            ex[i] = (x + t * dx + 0.5f - w / 2f) / half
            ey[i] = (y + t * dy + 0.5f - h / 2f) / half
            if (hypot(ex[i], ey[i]) > reach) continue
            free[i] = true
            seeds += i
        }
        seeds.sortByDescending { m[it] }
        val out = ArrayList<FloatArray>()
        for (s in seeds) {
            if (!free[s]) continue
            free[s] = false
            val ahead = walk(s, 1f, w, gx, gy, free)
            val back = walk(s, -1f, w, gx, gy, free)
            val all = back.reversed() + s + ahead
            if (all.size < MIN_LENGTH) continue
            val q = FloatArray(all.size * 2)
            all.forEachIndexed { n, i -> q[n * 2] = ex[i] * half; q[n * 2 + 1] = ey[i] * half }
            out += floatArrayOf(half) + q
        }
        return out
    }

    /** Идти вдоль контура, пока он не оборвётся или не повернёт резко. */
    private fun walk(from: Int, side: Float, w: Int, gx: FloatArray, gy: FloatArray, free: BooleanArray): List<Int> {
        val out = ArrayList<Int>()
        var i = from
        while (true) {
            val tx = -gy[i] * side
            val ty = gx[i] * side
            var best = -1
            var top = 0.5f
            for (dy in -1..1) for (dx in -1..1) {
                val j = i + dy * w + dx
                if (!free[j] || gx[i] * gx[j] + gy[i] * gy[j] < 0.93f) continue
                val along = (dx * tx + dy * ty) / hypot(dx.toFloat(), dy.toFloat())
                if (along > top) { top = along; best = j }
            }
            if (best < 0) return out
            free[best] = false
            out += best
            i = best
        }
    }

    /** Вес контура, если при этом угле он прямой; отклонение меряем в точках исходного кадра. */
    private fun straightness(c: FloatArray, angle: Float): Double {
        val half = c[0]
        val a = Math.toRadians(angle.toDouble()).toFloat()
        val n = c.size / 2
        val x = FloatArray(n)
        val y = FloatArray(n)
        val scale = FloatArray(n)
        var mx = 0f
        var my = 0f
        for (i in 0 until n) {
            val px = c[1 + i * 2]
            val py = c[2 + i * 2]
            val r = maxOf(hypot(px, py) / half, 1e-4f)
            val t = r * a
            val k = if (angle == 0f) 1f else tan(t) / r / a
            x[i] = px * k
            y[i] = py * k
            scale[i] = if (angle == 0f) 1f else sqrt(k / (cos(t) * cos(t)))
            mx += x[i]; my += y[i]
        }
        mx /= n; my /= n
        var xx = 0f; var yy = 0f; var xy = 0f
        for (i in 0 until n) { val u = x[i] - mx; val v = y[i] - my; xx += u * u; yy += v * v; xy += u * v }
        val d = 0.5f * atan2(2 * xy, xx - yy)
        val nx = -sin(d)
        val ny = cos(d)
        var e = 0f
        for (i in 0 until n) { val q = ((x[i] - mx) * nx + (y[i] - my) * ny) / scale[i]; e += q * q }
        return n * sqrt(n.toDouble()) * exp(-(e / n) / 0.16) // 0,4 точки
    }
}
