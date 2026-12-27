package com.vrvideo.app

/**
 * Очередь кадров режима «Качественно». Нейросеть считает только опорные кадры и делает это параллельно
 * с остальной работой, а глубина кадров между ними берётся из двух соседних опорных.
 * Кадр [S] ждёт в очереди, пока не готов опорный [K] после него.
 */
class DepthQueue<S, K : Any>(private val most: Int, private val io: Io<S, K>) {
    interface Io<S, K> {
        /** Уменьшенный кадр; null — видеочип ещё не отдал (только при wait = false). */
        fun pixels(s: S, wait: Boolean): ByteArray?
        fun isCut(px: ByteArray): Boolean
        /** Начать расчёт глубины в фоне. */
        fun key(s: S, px: ByteArray, cut: Boolean): K
        fun ready(k: K, wait: Boolean): Boolean
        fun draw(s: S, a: K, b: K?, mix: Float)
        fun free(s: S)
        fun drop(k: K)
        /** Сколько опорных кадров ещё считается. */
        fun backlog(): Int
    }

    private class Frame<S, K>(val slot: S, val pts: Long) {
        var seen = false
        var cut = false
        var key: K? = null
    }

    /** Столько кадров должно помещаться, чтобы опорный впереди всегда нашёлся и нейросеть не простаивала. */
    val capacity = most * 2 + 2
    // шаг между опорными подстраивается: нейросеть простаивает — чаще (точнее), не успевает — реже (быстрее)
    private var spacing = most
    private val frames = ArrayList<Frame<S, K>>()
    private var sinceKey = -1
    private var cur: K? = null
    private var curPts = 0L
    private var ended = false

    val full get() = frames.size >= capacity
    val empty get() = frames.isEmpty()

    fun add(s: S, pts: Long) { frames += Frame(s, pts) }
    fun end() { ended = true }

    /** Нарисовать следующий кадр, если всё готово. @return его время или null */
    fun next(wait: Boolean): Long? {
        for (f in frames) if (!f.seen && !see(f, false)) break // пораньше занять нейросеть
        val f = frames.firstOrNull() ?: return null
        if (!f.seen && !see(f, wait)) return null
        var b: K? = null
        var mix = 0f
        val k = f.key
        if (k != null) {
            if (!io.ready(k, wait)) return null
            cur?.let { io.drop(it) }
            cur = k
            curPts = f.pts
        } else {
            var n: Frame<S, K>? = null
            for (g in frames) {
                if (!g.seen && !see(g, wait)) return null
                if (g.key != null) { n = g; break }
            }
            if (n == null && !ended) return null
            if (n != null && !n.cut) { // через смену сцены глубину не смешиваем
                if (!io.ready(n.key!!, wait)) return null
                b = n.key
                mix = (f.pts - curPts).toFloat() / (n.pts - curPts)
            }
        }
        io.draw(f.slot, cur!!, b, mix)
        frames.removeAt(0)
        io.free(f.slot)
        return f.pts
    }

    private fun see(f: Frame<S, K>, wait: Boolean): Boolean {
        val px = io.pixels(f.slot, wait) ?: return false
        f.seen = true
        f.cut = io.isCut(px)
        sinceKey++
        if (f.cut || sinceKey == 0 || sinceKey >= spacing) {
            val busy = io.backlog()
            if (busy == 0) spacing = maxOf(2, spacing - 1) else if (busy > 1) spacing = minOf(most, spacing + 1)
            f.key = io.key(f.slot, px, f.cut)
            sinceKey = 0
        }
        return true
    }
}
