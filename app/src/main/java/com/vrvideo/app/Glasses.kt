package com.vrvideo.app

/** Раскладка для VR-очков: где на экране кадр каждого глаза. */
object Glasses {
    const val GAP = 62f // мм: обычное расстояние между зрачками
    val GAPS = 45f..85f
    val SIZES = 30f..300f

    class Box(val x: Int, val y: Int, val w: Int, val h: Int)

    /** Плоское видео на обычном экране: целиком на экран, near — во сколько раз приблизить. */
    fun fit(sw: Int, sh: Int, aspect: Float, near: Float): Box {
        val w = Math.round(minOf(sw.toFloat(), sh * aspect) * near)
        val h = Math.round(minOf(sh.toFloat(), sw / aspect) * near)
        return Box((sw - w) / 2, (sh - h) / 2, w, h)
    }

    /** Видимая часть увеличенного кадра с той же серединой: в ней место субтитрам и приборам. */
    fun seen(b: Box, left: Int, right: Int, sh: Int): Box {
        val mid = b.x + b.w / 2
        val w = maxOf(1, minOf(b.w / 2, mid - left, right - mid))
        val h = maxOf(1, minOf(b.h, sh) / 2)
        return Box(mid - w, sh / 2 - h, w * 2, h * 2)
    }

    /**
     * @param sw,sh экран в точках; dpmm — точек в миллиметре
     * @param aspect ширина кадра к высоте; 0 — панорама, занимает всю высоту
     * @param gap расстояние между серединами кадров, мм; size — размер, % (100 — кадры почти касаются друг друга)
     */
    fun place(sw: Int, sh: Int, dpmm: Float, aspect: Float, gap: Float, size: Float): List<Box> {
        val step = minOf(gap * dpmm, sw * 0.75f)
        var w = minOf(step, sw / 2f)
        var h = sh.toFloat()
        if (aspect > 0) { if (w / aspect <= h) h = w / aspect else w = h * aspect }
        val bw = maxOf(2, Math.round(w * size / 100))
        val bh = maxOf(2, Math.round(h * size / 100))
        return listOf(-1, 1).map { side -> Box(Math.round(sw / 2f + side * step / 2 - bw / 2f), (sh - bh) / 2, bw, bh) }
    }
}
