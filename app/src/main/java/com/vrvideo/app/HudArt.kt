package com.vrvideo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Что показывают приборы внутри очков. */
class HudState(
    val time: String, val battery: Int, val heat: Float,
    val at: Int, val length: Int,
    val title: String,
    val heading: Float? = null,                       // куда повёрнута голова в панораме, градусы
    val message: String = "",
    val menu: List<Pair<String, String>>? = null, val row: Int = 0
)

/** Библиотека в очках: cells — видимые видео, row — выбранное среди них, at — его номер из count. */
class LibraryState(
    val time: String, val battery: Int, val title: String, val more: Boolean,
    val cells: List<Cell>, val row: Int, val at: Int, val count: Int, val message: String
) {
    class Cell(val name: String, val note: String, val image: Bitmap?)
}

/** Весь рисунок интерфейса «внутри шлема»: рамки, шкалы, приборы. Размеры — в точках, u — одна единица (dp). */
object HudArt {
    const val BG = 0xFF07080B.toInt()
    const val PANEL = 0xFF0F1217.toInt()
    const val LINE = 0xFF33404B.toInt()
    const val SOFT = 0xFF8C9BA7.toInt()
    const val TEXT = 0xFFEAF0F4.toInt()
    private const val DARK = 0x99000000.toInt()
    const val RED = 0xFFFF1744.toInt()
    const val HOT = 45f // с такого нагрева батареи предупреждаем
    const val AMBER = 0xFFFFB13D.toInt()

    private val font: Typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val bold: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    private val p = ThreadLocal.withInitial { Paint(Paint.ANTI_ALIAS_FLAG) }

    private fun fade(c: Int, a: Float): Int = (c and 0xFFFFFF) or (((c ushr 24) * a.coerceIn(0f, 1f)).toInt() shl 24)

    // первый проход приборов в очках: тёмная обводка, чтобы они читались на светлом видео
    private val halo = ThreadLocal.withInitial { 0f }

    private fun line(color: Int, w: Float) = p.get()!!.apply {
        val e = halo.get()!!
        this.color = if (e > 0) fade(DARK, (color ushr 24) / 255f) else color
        style = Paint.Style.STROKE; strokeWidth = w + e
    }
    private fun fill(color: Int): Paint { // в проходе с обводкой заливка тоже даёт край
        val e = halo.get()!!
        return if (e > 0) line(color, 0f).apply { style = Paint.Style.FILL_AND_STROKE } else p.get()!!.apply { this.color = color; style = Paint.Style.FILL }
    }

    private fun Canvas.text(s: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT, heavy: Boolean = false, space: Float = 0.04f) {
        val q = fill(color)
        q.typeface = if (heavy) bold else font
        q.textSize = size
        q.textAlign = align
        q.letterSpacing = space
        drawText(s, x, y, q)
    }

    private fun fit(s: String, size: Float, room: Float): String {
        val q = p.get()!!
        q.typeface = font; q.textSize = size; q.letterSpacing = 0.04f
        if (q.measureText(s) <= room) return s
        var n = s.length
        while (n > 1 && q.measureText(s.substring(0, n) + "…") > room) n--
        return s.substring(0, n) + "…"
    }

    /** Пластина со срезанными углами: левый верхний и правый нижний. */
    private fun plate(l: Float, t: Float, r: Float, b: Float, cut: Float) = Path().apply {
        moveTo(l + cut, t); lineTo(r, t); lineTo(r, b - cut); lineTo(r - cut, b); lineTo(l, b); lineTo(l, t + cut); close()
    }

    // ---------- детали экрана ----------

    /** Фон: еле видная разметка визора. */
    fun backdrop(c: Canvas, w: Float, h: Float, u: Float) {
        c.drawRect(0f, 0f, w, h, fill(BG))
        val step = 48 * u
        var y = step
        while (y < h) {
            c.drawLine(0f, y, 6 * u, y, line(LINE, u))
            c.drawLine(w - 6 * u, y, w, y, line(LINE, u))
            for (i in 1..3) c.drawLine(0f, y - i * step / 4, 3 * u, y - i * step / 4, line(fade(LINE, 0.6f), u))
            y += step
        }
    }

    /** kind: panel, btn, main, item, segment, play. */
    fun panel(c: Canvas, w: Float, h: Float, u: Float, kind: String, on: Boolean, down: Boolean) {
        val e = u / 2
        when (kind) {
            "panel" -> {
                val s = plate(e, e, w - e, h - e, 14 * u)
                c.drawPath(s, fill(PANEL))
                c.drawPath(s, line(LINE, u))
                // уголки поярче держат взгляд внутри панели
                c.drawLine(w - 26 * u, e, w - e, e, line(RED, 2 * u)); c.drawLine(w - e, e, w - e, 12 * u, line(RED, 2 * u))
                c.drawLine(e, h - 12 * u, e, h - e, line(SOFT, 2 * u)); c.drawLine(e, h - e, 26 * u, h - e, line(SOFT, 2 * u))
            }
            "segment" -> {
                val s = plate(e, e, w - e, h - e, 8 * u)
                c.drawPath(s, fill(PANEL)); c.drawPath(s, line(LINE, u))
            }
            "item" -> if (on) {
                c.drawPath(plate(e, e, w - e, h - e, 7 * u), fill(fade(RED, 0.22f)))
                c.drawPath(plate(e, e, w - e, h - e, 7 * u), line(RED, 1.2f * u))
                c.drawRect(w * 0.3f, h - 3 * u, w * 0.7f, h - u, fill(RED))
            } else if (down) c.drawPath(plate(e, e, w - e, h - e, 7 * u), fill(0x22FFFFFF))
            "main" -> {
                val s = plate(e, e, w - e, h - e, 14 * u)
                c.drawPath(s, fill(if (down) 0xFFC4102F.toInt() else RED))
                for (i in 0..2) c.drawLine(w - (18 + i * 6) * u, h * 0.32f, w - (18 + i * 6) * u, h * 0.68f, line(0x66FFFFFF, 1.5f * u))
            }
            else -> { // btn, play
                val s = plate(e, e, w - e, h - e, (if (kind == "play") 9 else 12) * u)
                c.drawPath(s, fill(if (down) 0xFF24303A.toInt() else if (on) fade(RED, 0.3f) else if (kind == "play") 0xD9141A20.toInt() else 0xFF141A20.toInt()))
                c.drawPath(s, line(if (on) RED else 0xFF4A5A67.toInt(), u))
                c.drawRect(0f, h * 0.3f, 2.5f * u, h * 0.7f, fill(if (on) RED else SOFT))
            }
        }
    }

    /** Шкала ползунка: деления и заполнение. */
    fun track(c: Canvas, w: Float, h: Float, u: Float, value: Float) {
        val y = h / 2
        val n = maxOf(10, (w / (9 * u)).toInt())
        for (i in 0..n) {
            val x = w * i / n
            val lit = i <= n * value + 0.01f
            val big = i % 5 == 0
            c.drawLine(x, y - (if (big) 6 else 3) * u, x, y + (if (big) 6 else 3) * u, line(if (lit) RED else LINE, 1.5f * u))
        }
        c.drawLine(0f, y, w, y, line(LINE, u))
        c.drawLine(0f, y, w * value, y, line(RED, 2 * u))
    }

    fun thumb(c: Canvas, w: Float, h: Float, u: Float) {
        val s = Path().apply { moveTo(w / 2, h * 0.12f); lineTo(w * 0.88f, h / 2); lineTo(w / 2, h * 0.88f); lineTo(w * 0.12f, h / 2); close() }
        c.drawPath(s, fill(BG)); c.drawPath(s, line(TEXT, 2 * u))
        c.drawCircle(w / 2, h / 2, 2.5f * u, fill(RED))
    }

    /** Шапка: верхний край визора с приборами. boot 0..1 — включение. */
    fun header(c: Canvas, w: Float, h: Float, u: Float, boot: Float, time: String, battery: Int, heat: Float, status: String, alert: Boolean) {
        val b = boot.coerceIn(0f, 1f)
        val draw = (b * 1.6f).coerceAtMost(1f)
        val glow = ((b - 0.35f) / 0.65f).coerceIn(0f, 1f)
        // кромка визора: две дуги расходятся от середины
        for (side in listOf(-1f, 1f)) {
            val path = Path()
            for (i in 0..40) {
                val t = i / 40f * draw
                val x = w / 2 + side * t * w / 2
                val y = h * 0.80f - (t * t * t) * h * 0.42f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            c.drawPath(path, line(RED, 2 * u))
            for (i in 1..14) {
                val t = i / 15f
                if (t > draw) break
                val x = w / 2 + side * t * w / 2
                val y = h * 0.80f - (t * t * t) * h * 0.42f
                c.drawLine(x, y + 5 * u, x, y + (if (i % 5 == 0) 14 else 9) * u, line(fade(SOFT, 0.7f), u))
            }
        }
        c.drawPath(Path().apply { moveTo(w / 2 - 7 * u, h * 0.80f + 5 * u); lineTo(w / 2 + 7 * u, h * 0.80f + 5 * u); lineTo(w / 2, h * 0.80f + 13 * u); close() }, fill(fade(RED, glow)))
        c.text("VR ВИДЕО", w / 2, h * 0.42f, 25 * u, fade(TEXT, glow), Paint.Align.CENTER, true, 0.16f)
        c.text(status, w / 2, h * 0.42f + 20 * u, 12.5f * u, fade(if (alert) AMBER else SOFT, glow), Paint.Align.CENTER, space = 0.12f)
        c.text(time, 0f, 18 * u, 17 * u, fade(TEXT, glow), heavy = true)
        cells(c, w - 58 * u, 6 * u, 58 * u, 9 * u, u, battery / 100f * glow, if (battery <= 20) RED else TEXT)
        c.text("$battery%", w, 31 * u, 12 * u, fade(SOFT, glow), Paint.Align.RIGHT)
        if (heat > 0) c.text("${heat.roundToInt()}°C", 0f, 35 * u, 12 * u, fade(if (heat >= HOT) AMBER else SOFT, glow))
    }

    /** Полоска из ячеек. */
    private fun cells(c: Canvas, x: Float, y: Float, w: Float, h: Float, u: Float, value: Float, color: Int, n: Int = 10) {
        val s = w / n
        for (i in 0 until n) c.drawRect(x + i * s, y, x + (i + 1) * s - 1.5f * u, y + h, fill(if (i < value * n - 0.01f) color else LINE))
    }

    /** Прибор конвертации: круговая шкала, внутри проценты, по бокам скорость и остаток. */
    fun gauge(c: Canvas, w: Float, h: Float, u: Float, percent: Int, spin: Float, speed: String, left: String) {
        val x = w / 2
        val y = h / 2
        val r = h * 0.44f
        val n = 60
        for (i in 0 until n) {
            val a = Math.toRadians(-90.0 + 360.0 * i / n)
            val lit = i < n * percent / 100f
            val len = (if (i % 5 == 0) 13 else 9) * u
            c.drawLine(x + cos(a).toFloat() * (r - len), y + sin(a).toFloat() * (r - len), x + cos(a).toFloat() * r, y + sin(a).toFloat() * r, line(if (lit) RED else LINE, 2.2f * u))
        }
        val q = r - 21 * u
        if (spin >= 0) for (k in 0..2) c.drawArc(x - q, y - q, x + q, y + q, spin * 360 + k * 120, 42f, false, line(AMBER, 1.5f * u))
        c.text("$percent", x, y + 13 * u, 38 * u, TEXT, Paint.Align.CENTER, true, 0f)
        c.text("%", x, y + 29 * u, 12 * u, SOFT, Paint.Align.CENTER)
        val room = x - r - 14 * u
        for ((side, name, value) in listOf(Triple(0, "СКОРОСТЬ", speed), Triple(1, "ОСТАЛОСЬ", left))) {
            if (value.isEmpty()) continue
            val at = if (side == 0) 0f else w
            val al = if (side == 0) Paint.Align.LEFT else Paint.Align.RIGHT
            c.text(name, at, y - 7 * u, 11 * u, SOFT, al, space = 0.1f)
            var size = 17 * u
            val q = p.get()!!
            q.typeface = bold; q.letterSpacing = 0.04f
            do { size -= u; q.textSize = size } while (size > 9 * u && q.measureText(value) > room)
            c.text(value, at, y + 13 * u, size, TEXT, al, true)
            c.drawLine(if (side == 0) 0f else x + r + 10 * u, y + 21 * u, if (side == 0) room else w, y + 21 * u, line(LINE, u))
        }
    }

    // ---------- внутри очков ----------

    /** Приборы поверх видео для одного глаза. Всё важное ближе к середине: края линз мутные. */
    fun glasses(c: Canvas, w: Float, h: Float, s: HudState) {
        val u = minOf(w / 420f, h / 230f)
        halo.set(2.4f * u)
        frame(c, w, h, u, s)
        halo.set(0f)
        frame(c, w, h, u, s)
        if (s.menu != null) menu(c, w / 2, h / 2, u, s.menu, s.row)
        else if (s.message.isNotEmpty()) message(c, w / 2, h * 0.7f, u, s.message) // ниже середины, чтобы не закрывать картинку
    }

    private fun message(c: Canvas, x: Float, y: Float, u: Float, m: String) {
        val q = p.get()!!
        q.typeface = bold; q.textSize = 17 * u; q.letterSpacing = 0.06f
        val half = q.measureText(m) / 2 + 18 * u
        c.drawPath(plate(x - half, y - 17 * u, x + half, y + 17 * u, 9 * u), fill(0xCC07080B.toInt()))
        for (d in listOf(-1f, 1f)) c.drawPath(Path().apply {
            moveTo(x + d * (half - 9 * u), y - 17 * u); lineTo(x + d * half, y - 17 * u); lineTo(x + d * half, y + 17 * u); lineTo(x + d * (half - 9 * u), y + 17 * u)
        }, line(RED, 1.8f * u))
        c.text(m, x, y + 6 * u, 17 * u, TEXT, Paint.Align.CENTER, true, 0.06f)
    }

    private fun frame(c: Canvas, w: Float, h: Float, u: Float, s: HudState) {
        val l = w * 0.09f
        val r = w * 0.91f
        val t = h * 0.10f
        val b = h * 0.90f
        val x = w / 2
        // углы рамки
        for ((cx, dx) in listOf(l to 1f, r to -1f)) for ((cy, dy) in listOf(t to 1f, b to -1f)) {
            c.drawPath(Path().apply { moveTo(cx, cy + dy * 26 * u); lineTo(cx, cy + dy * 9 * u); lineTo(cx + dx * 9 * u, cy); lineTo(cx + dx * 34 * u, cy) }, line(0xCCEAF0F4.toInt(), 1.6f * u))
        }
        val head = s.heading
        if (head != null) compass(c, x, t + 2 * u, w * 0.46f, u, head)
        else c.text(fit(s.title, 11 * u, w * 0.46f), x, t + 10 * u, 11 * u, TEXT, Paint.Align.CENTER)
        // слева время и заряд, справа нагрев
        c.text(s.time, l + 12 * u, t + 24 * u, 15 * u, TEXT, heavy = true)
        column(c, l + 6 * u, t + 40 * u, b - 46 * u, u, s.battery / 100f, if (s.battery <= 20) RED else TEXT)
        c.text("${s.battery}%", l + 18 * u, b - 47 * u, 11 * u, if (s.battery <= 20) RED else TEXT)
        if (s.heat > 0) {
            val hot = s.heat >= HOT
            column(c, r - 6 * u, t + 40 * u, b - 46 * u, u, (s.heat - 25) / 25, if (hot) AMBER else TEXT)
            c.text("${s.heat.roundToInt()}°C", r - 18 * u, b - 47 * u, 11 * u, if (hot) AMBER else TEXT, Paint.Align.RIGHT)
        }
        // время видео
        val pl = l + 46 * u
        val pr = r - 46 * u
        val y = b - 8 * u
        val k = if (s.length > 0) (s.at.toFloat() / s.length).coerceIn(0f, 1f) else 0f
        for (i in 0..20) c.drawLine(pl + (pr - pl) * i / 20, y - (if (i % 5 == 0) 6 else 3) * u, pl + (pr - pl) * i / 20, y, line(0x99EAF0F4.toInt(), u))
        c.drawLine(pl, y, pr, y, line(0x99EAF0F4.toInt(), u))
        c.drawLine(pl, y, pl + (pr - pl) * k, y, line(RED, 3 * u))
        c.drawCircle(pl + (pr - pl) * k, y, 3.5f * u, fill(TEXT))
        c.text(clock(s.at), pl, y - 11 * u, 11 * u, TEXT)
        c.text(clock(s.length), pr, y - 11 * u, 11 * u, TEXT, Paint.Align.RIGHT)
    }

    private fun column(c: Canvas, x: Float, t: Float, b: Float, u: Float, value: Float, color: Int) {
        val n = 14
        for (i in 0 until n) {
            val y = b - (b - t) * i / (n - 1)
            c.drawLine(x - 4 * u, y, x + 4 * u, y, line(if (i < n * value) color else 0x66EAF0F4, 1.8f * u))
        }
    }

    /** Лента направлений: где в панораме перёд, бока и спина. */
    private fun compass(c: Canvas, x: Float, y: Float, w: Float, u: Float, heading: Float) {
        val span = 120f
        val from = heading - span / 2
        var a = Math.ceil(from / 10.0).toInt() * 10
        while (a <= from + span) {
            val px = x - w / 2 + (a - from) / span * w
            val edge = 1 - kotlin.math.abs(px - x) / (w / 2) * 0.75f
            val d = ((a % 360) + 540) % 360 - 180
            val name = when (d) { 0 -> "ПЕРЁД"; 90 -> "ВПРАВО"; -90 -> "ВЛЕВО"; -180, 180 -> "СЗАДИ"; else -> "" }
            c.drawLine(px, y, px, y + (if (d % 30 == 0) 7 else 4) * u, line(fade(if (d == 0) RED else TEXT, edge), 1.4f * u))
            if (name.isNotEmpty()) c.text(name, px, y + 18 * u, 9.5f * u, fade(if (d == 0) RED else TEXT, edge), Paint.Align.CENTER, true)
            else if (d % 30 == 0) c.text("${kotlin.math.abs(d)}", px, y + 17 * u, 9 * u, fade(TEXT, edge), Paint.Align.CENTER)
            a += 10
        }
        c.drawPath(Path().apply { moveTo(x - 4 * u, y - 7 * u); lineTo(x + 4 * u, y - 7 * u); lineTo(x, y - u); close() }, fill(RED))
    }

    private const val ROWS = 7 // столько строк меню видно разом, остальные прокручиваются

    private fun menu(c: Canvas, x: Float, y: Float, u: Float, all: List<Pair<String, String>>, at: Int) {
        val from = (at - ROWS / 2).coerceIn(0, maxOf(0, all.size - ROWS))
        val rows = all.subList(from, minOf(all.size, from + ROWS))
        val row = at - from
        val rh = 18 * u
        val half = 92 * u
        val top = y - rh * rows.size / 2
        c.drawPath(plate(x - half, top - 6 * u, x + half, top + rh * rows.size + 6 * u, 10 * u), fill(0xD907080B.toInt()))
        c.drawPath(plate(x - half, top - 6 * u, x + half, top + rh * rows.size + 6 * u, 10 * u), line(0x99EAF0F4.toInt(), u))
        val end = top + rh * rows.size
        if (from > 0) c.drawPath(Path().apply { moveTo(x - 6 * u, top - 9 * u); lineTo(x + 6 * u, top - 9 * u); lineTo(x, top - 15 * u); close() }, fill(RED))
        if (from + rows.size < all.size) c.drawPath(Path().apply { moveTo(x - 6 * u, end + 9 * u); lineTo(x + 6 * u, end + 9 * u); lineTo(x, end + 15 * u); close() }, fill(RED))
        rows.forEachIndexed { i, (name, value) ->
            val ry = top + rh * i
            if (i == row) {
                c.drawRect(x - half + 5 * u, ry + u, x + half - 5 * u, ry + rh - u, fill(fade(RED, 0.35f)))
                c.drawRect(x - half + 5 * u, ry + u, x - half + 7.5f * u, ry + rh - u, fill(RED))
            }
            c.text(name, x - half + 13 * u, ry + rh * 0.7f, 11 * u, if (i == row) TEXT else 0xFFC3CDD5.toInt())
            if (value.isNotEmpty()) c.text(if (i == row) "‹ $value ›" else value, x + half - 11 * u, ry + rh * 0.7f, 11 * u, if (i == row) TEXT else SOFT, Paint.Align.RIGHT, i == row)
        }
    }

    const val COLS = 3
    const val CELLS = 6

    /** С какого видео начинать, чтобы выбранное попало в два видимых ряда. */
    fun firstShown(at: Int, count: Int): Int {
        val rows = (count + COLS - 1) / COLS
        return (at / COLS).coerceAtMost(maxOf(0, rows - CELLS / COLS)) * COLS
    }

    fun library(c: Canvas, w: Float, h: Float, s: LibraryState) {
        val u = minOf(w / 420f, h / 230f)
        c.drawRect(0f, 0f, w, h, fill(BG))
        val x = w / 2
        val top = h / 2 - 92 * u
        val cw = 98 * u
        val ch = 55 * u
        val gap = 9 * u
        val left = x - (cw * COLS + gap * (COLS - 1)) / 2
        val right = 2 * x - left
        c.text(s.time, left, top + 8 * u, 12 * u, TEXT, heavy = true)
        c.text("${s.battery}%", right, top + 8 * u, 12 * u, if (s.battery <= 20) RED else SOFT, Paint.Align.RIGHT)
        c.text(fit(s.title, 13 * u, 150 * u), x, top + 8 * u, 13 * u, TEXT, Paint.Align.CENTER, true, 0.1f)
        if (s.more) {
            c.text("‹ L1", x - 84 * u, top + 8 * u, 10 * u, SOFT, Paint.Align.RIGHT)
            c.text("R1 ›", x + 84 * u, top + 8 * u, 10 * u, SOFT)
        }
        c.drawLine(left, top + 15 * u, right, top + 15 * u, line(LINE, u))
        s.cells.forEachIndexed { i, a ->
            val l = left + (i % COLS) * (cw + gap)
            val t = top + 23 * u + (i / COLS) * (ch + 27 * u)
            c.drawRect(l, t, l + cw, t + ch, fill(PANEL))
            a.image?.let { m ->
                // картинка вписана целиком: по ней видно, обычное это видео или пара кадров
                val k = minOf(cw / m.width, ch / m.height)
                val iw = m.width * k / 2
                val ih = m.height * k / 2
                c.drawBitmap(m, null as Rect?, RectF(l + cw / 2 - iw, t + ch / 2 - ih, l + cw / 2 + iw, t + ch / 2 + ih), fill(TEXT))
            }
            val on = i == s.row
            c.drawRect(l, t, l + cw, t + ch, line(if (on) RED else LINE, if (on) 2.5f * u else u))
            c.text(fit(a.name, 8.5f * u, cw), l, t + ch + 10 * u, 8.5f * u, if (on) TEXT else SOFT)
            c.text(fit(a.note, 7.5f * u, cw), l, t + ch + 19 * u, 7.5f * u, if (on) RED else SOFT)
        }
        if (s.count > 0) c.text("${s.at + 1} / ${s.count}", right, h / 2 + 100 * u, 9 * u, SOFT, Paint.Align.RIGHT)
        c.text("A — смотреть    B — выйти", left, h / 2 + 100 * u, 9 * u, SOFT)
        if (s.message.isNotEmpty()) message(c, x, h / 2, u, fit(s.message, 17 * u, 280 * u))
    }

    fun clock(ms: Int): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
