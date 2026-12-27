package com.vrvideo.app

import kotlin.math.abs

/** Приводит ответ нейросети к 0..1 и убирает мерцание глубины между кадрами. */
class DepthPost(private val n: Int) {
    private var lo = 0f
    private var hi = 0f
    private var ready = false
    private val out = FloatArray(n)

    /** @param cut началась новая сцена — прошлую глубину не учитывать. Результат — новый массив. */
    fun apply(raw: FloatArray, cut: Boolean): FloatArray {
        val (a, b) = range(raw)
        val fresh = cut || !ready
        val k = if (fresh) 1f else 0.18f // границы глубины плывут медленно
        lo += (a - lo) * k
        hi += (b - hi) * k
        val span = maxOf(hi - lo, 1e-3f)
        val m = if (fresh) 1f else 0.8f
        for (i in 0 until n) {
            val d = ((raw[i] - lo) / span).coerceIn(0f, 1f)
            out[i] += (d - out[i]) * m
        }
        ready = true
        return out.copyOf()
    }

    /** Значения, ниже и выше которых лежит по 2% точек. */
    private fun range(raw: FloatArray): Pair<Float, Float> {
        var min = raw[0]
        var max = raw[0]
        for (v in raw) { if (v < min) min = v; if (v > max) max = v }
        val step = (max - min) / 1024
        if (step <= 0f) return min to max
        val bins = IntArray(1025)
        for (v in raw) bins[((v - min) / step).toInt()]++
        val skip = n / 50
        var i = 0
        var sum = bins[0]
        while (sum <= skip) sum += bins[++i]
        var j = 1024
        sum = bins[j]
        while (sum <= skip) sum += bins[--j]
        return min + i * step to min + (j + 1) * step
    }
}

/** Яркость уменьшенного кадра RGBA n×n, сетка 64×64. */
fun luma(px: ByteArray, n: Int): IntArray {
    val k = n / 64
    return IntArray(64 * 64) { i ->
        val p = (i / 64 * k * n + i % 64 * k) * 4
        ((px[p].toInt() and 255) * 2 + (px[p + 1].toInt() and 255) * 5 + (px[p + 2].toInt() and 255)) shr 3
    }
}

/** Смена сцены: заметно изменилась и картинка, и её распределение яркости. */
class SceneCut {
    private var prev: IntArray? = null
    private var prevHist = IntArray(32)

    fun isCut(luma: IntArray): Boolean {
        val hist = IntArray(32)
        for (v in luma) hist[v shr 3]++
        val p = prev
        var cut = true
        if (p != null) {
            var diff = 0L
            for (i in luma.indices) diff += abs(luma[i] - p[i])
            var h = 0
            for (i in 0 until 32) h += abs(hist[i] - prevHist[i])
            cut = diff > luma.size * 22L && h > luma.size * 0.35
        }
        prev = luma
        prevHist = hist
        return cut
    }
}

/** MONO бывает только у панорам: один кадр на оба глаза. */
enum class Layout { SBS, OU, MONO }
class Detected(val layout: Layout, val half: Boolean, val proj: Proj = Proj.FLAT)

object Detect {
    /** По имени файла: так 3D-фильмы обычно и помечают. */
    fun byName(name: String, w: Int, h: Int): Detected? {
        val s = " " + name.lowercase().replace(Regex("[^a-z0-9]+"), " ") + " "
        fun has(vararg k: String) = k.any { " $it " in s }
        val l = when {
            has("hsbs", "h sbs", "half sbs", "sbs", "fsbs", "f sbs", "full sbs", "3dh", "side by side") -> Layout.SBS
            has("hou", "h ou", "half ou", "ou", "fou", "htab", "h tab", "tab", "3dv", "over under", "top bottom") -> Layout.OU
            else -> return null
        }
        // «_SBS» у кадра 2:1 — почти всегда 180°, «_OU» у квадратного — 360°
        val r = w.toFloat() / h
        val half = halfByName(name)
        val marked = half != null
        val p = when {
            !marked && l == Layout.SBS && abs(r / 2 - 1) < 0.03f -> Proj.P180
            !marked && l == Layout.OU && abs(r - 1) < 0.03f -> Proj.P360
            else -> Proj.FLAT
        }
        return Detected(l, half ?: halfByShape(l, w, h), p)
    }

    private fun halfByName(name: String): Boolean? {
        val s = " " + name.lowercase().replace(Regex("[^a-z0-9]+"), " ") + " "
        fun has(vararg k: String) = k.any { " $it " in s }
        return when {
            has("hsbs", "h sbs", "half", "hou", "h ou", "htab", "h tab") -> true
            has("fsbs", "f sbs", "fou", "f ou", "full") -> false
            else -> null
        }
    }

    /** Привычные форматы видео и насколько они редки. */
    private val SHAPES = listOf(
        16f / 9 to 0f, 9f / 16 to 0.3f, 4f / 3 to 0.4f, 1.85f to 0.5f, 2.37f to 0.5f, 1f to 0.6f,
        2f to 0.7f, 3f / 4 to 0.9f, 1.5f to 0.9f, 2f / 3 to 1.2f, 4f / 5 to 1.2f, 0.48f to 1.3f
    )

    private fun oddity(r: Float) = minOf(4f, SHAPES.minOf { (s, rare) -> rare + (abs(kotlin.math.ln(r / s)) / 0.025f).let { it * it } * 0.5f })

    /** Больше нуля — кадр каждого глаза сжат вдвое: смотрим, какой формат получится у готового видео. */
    private fun halfOdds(l: Layout, w: Int, h: Int): Float {
        val r = w.toFloat() / h
        return oddity(if (l == Layout.SBS) r / 2 else r * 2) - oddity(r)
    }

    fun halfByShape(l: Layout, w: Int, h: Int) = halfOdds(l, w, h) >= 0

    /** Сжат ли кадр глаза: формат кадра плюс то, что видит нейросеть (вытянуты ли предметы). */
    private fun half(frames: List<IntArray>, squeeze: ScanNet, l: Layout, w: Int, h: Int): Boolean {
        // сжатый квадрат 1:1 из центра кадра глаза, в настоящих точках видео
        val ew = if (l == Layout.SBS) w / 2f else w.toFloat()
        val eh = if (l == Layout.OU) h / 2f else h.toFloat()
        val m = minOf(ew, eh)
        val seen = if (l == Layout.SBS) 1 else 2
        val vote = frames.map {
            val p = squeeze.classify(Scan.eye(it, l, m / ew, m / eh))
            kotlin.math.ln((p[seen] + 0.02f) / (p[0] + 0.02f))
        }.average().toFloat()
        return halfOdds(l, w, h) + vote * VOTE >= 0
    }

    private const val VOTE = 0.85f

    /**
     * По картинке — это главный способ; название лишь помогает в сомнительных случаях.
     * @param frames серые кадры, сжатые в квадрат [Scan.N]
     * @return null — обычное видео
     */
    fun byPicture(frames: List<IntArray>, net: ScanNet, squeeze: ScanNet, name: String, w: Int, h: Int): Detected? {
        val hint = byName(name, w, h)
        fun twins(l: Layout) = frames.map { Scan.twins(it, l) }.filter { it >= 0 }
        val a = twins(Layout.SBS)
        val b = twins(Layout.OU)
        if (a.isEmpty() && b.isEmpty()) return Pano.byName(name, w, h) ?: hint // одни пустые кадры
        val sbs = if (a.isEmpty()) 0.0 else a.average()
        val ou = if (b.isEmpty()) 0.0 else b.average()
        // название или характерная форма кадра разрешают поверить менее чёткому совпадению
        val r = w.toFloat() / h
        fun enough(v: Double, l: Layout) = v > when {
            hint?.layout == l -> 0.2
            if (l == Layout.SBS) r > 2.7f else r < 1.05f && r > 0.8f -> 0.33
            else -> 0.42
        }
        val l = when {
            sbs >= ou && enough(sbs, Layout.SBS) -> Layout.SBS
            enough(ou, Layout.OU) -> Layout.OU
            enough(sbs, Layout.SBS) -> Layout.SBS
            else -> Layout.MONO
        }
        val p = FloatArray(4)
        for (f in frames) net.classify(Scan.eye(f, l)).forEachIndexed { i, v -> p[i] += v / frames.size }
        // форма одного глаза: квадрат чаще всего 180°, ровно 2:1 — 360°
        val eye = when (l) { Layout.SBS -> r / 2; Layout.OU -> r * 2; Layout.MONO -> r }
        if (abs(eye - 1) < 0.02f) { p[Proj.P180.ordinal] *= 5f; p[Proj.FISH.ordinal] *= 5f }
        if (abs(eye / 2 - 1) < 0.02f) p[Proj.P360.ordinal] *= 5f
        else if (l == Layout.SBS) p[Proj.P360.ordinal] *= 0.3f // две полные сферы рядом встречаются редко
        // у панорамы глаз не бывает вертикальным: это обычное вертикальное 3D
        if (eye < 0.8f) for (i in 1..3) p[i] *= 0.1f
        val sum = p.sum()
        val proj = Proj.entries[p.indices.maxBy { p[it] }]
        if (l == Layout.MONO && r in 1.4f..1.85f && frames.count { Scan.looksCube(it) } * 2 > frames.size) return Detected(Layout.MONO, false, Proj.EAC)
        // обычное видео встречается чаще всего, поэтому одиночный кадр называем панорамой только уверенно
        if (l == Layout.MONO && p[0] / sum > 0.25f) return null
        val half = proj == Proj.FLAT && ((if (hint?.layout == l) halfByName(name) else null) ?: half(frames, squeeze, l, w, h))
        return Detected(l, half, proj)
    }
}
