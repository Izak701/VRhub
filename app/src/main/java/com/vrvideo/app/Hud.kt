package com.vrvideo.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.os.BatteryManager
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Подключение рисунка из HudArt к экрану Android и к очкам.

/** Заряд в процентах и нагрев батареи в градусах; 0 — телефон не сказал. */
class Telemetry(val battery: Int, val heat: Float) {
    companion object {
        fun read(c: Context): Telemetry {
            val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Telemetry(100, 0f)
            return Telemetry(
                i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1),
                i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            )
        }
        fun time(): String = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date())
    }
}

/** Подложка кнопки или панели; вид берётся из тега в стиле. */
class HudBack(private val u: Float, private val kind: String) : Drawable() {
    private var on = false
    private var down = false
    private var dim = 255
    override fun isStateful() = true
    override fun onStateChange(s: IntArray): Boolean {
        val a = android.R.attr.state_selected in s || android.R.attr.state_focused in s
        val b = android.R.attr.state_pressed in s
        if (a == on && b == down) return false
        on = a; down = b
        invalidateSelf()
        return true
    }
    override fun draw(c: Canvas) {
        val b = bounds
        c.save()
        c.translate(b.left.toFloat(), b.top.toFloat())
        if (kind == "back") HudArt.backdrop(c, b.width().toFloat(), b.height().toFloat(), u)
        else HudArt.panel(c, b.width().toFloat(), b.height().toFloat(), u, kind, on, down)
        c.restore()
    }
    override fun setAlpha(a: Int) { dim = a }
    override fun getAlpha() = dim
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Шкала ползунка и его бегунок. */
private class HudTrack(private val u: Float, private val thumb: Boolean) : Drawable() {
    override fun draw(c: Canvas) {
        val b = bounds
        c.save()
        c.translate(b.left.toFloat(), b.top.toFloat())
        if (thumb) HudArt.thumb(c, b.width().toFloat(), b.height().toFloat(), u)
        else HudArt.track(c, b.width().toFloat(), b.height().toFloat(), u, level / 10000f)
        c.restore()
    }
    override fun onLevelChange(l: Int): Boolean { invalidateSelf(); return true }
    override fun getIntrinsicWidth() = if (thumb) (24 * u).toInt() else -1
    override fun getIntrinsicHeight() = (24 * u).toInt()
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Одеть экран: каждому элементу с тегом — своя подложка, каждому ползунку — шкала. */
fun dress(v: View) {
    val u = v.resources.displayMetrics.density
    (v.tag as? String)?.let { v.background = HudBack(u, it) }
    if (v is SeekBar) {
        // вторая, пустая полоса нужна: иначе Android обнуляет через неё основную
        v.progressDrawable = LayerDrawable(arrayOf(ColorDrawable(Color.TRANSPARENT), HudTrack(u, false))).apply {
            setId(0, android.R.id.secondaryProgress)
            setId(1, android.R.id.progress)
        }
        v.maxHeight = (24 * u).toInt()
        v.thumb = HudTrack(u, true)
        v.splitTrack = false
        v.background = null
    }
    if (v is ViewGroup) for (i in 0 until v.childCount) dress(v.getChildAt(i))
}

/** Шапка главного экрана: край визора, время, заряд, нагрев и что сейчас происходит. */
class HudHeader(c: Context, a: AttributeSet?) : View(c, a) {
    private val u = resources.displayMetrics.density
    private var started = 0L
    private var data = Telemetry.read(c)
    var status = ""
        set(s) { if (s != field) { field = s; contentDescription = "VR Видео. $s"; invalidate() } }
    private val tick = object : Runnable {
        override fun run() { data = Telemetry.read(context); invalidate(); postDelayed(this, 5_000) }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); started = SystemClock.uptimeMillis() }
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        removeCallbacks(tick)
        if (v == VISIBLE) post(tick)
    }
    override fun onDraw(c: Canvas) {
        val t = (SystemClock.uptimeMillis() - started) / 900f
        val hot = data.heat >= HudArt.HOT
        HudArt.header(c, width.toFloat(), height.toFloat(), u, t, Telemetry.time(), data.battery, data.heat, if (hot) "ТЕЛЕФОН НАГРЕЛСЯ" else status, hot)
        if (t < 1) postInvalidateOnAnimation()
    }
}

/** Прибор конвертации. */
class HudGauge(c: Context, a: AttributeSet?) : View(c, a) {
    private val u = resources.displayMetrics.density
    private var percent = 0
    private var speed = ""
    private var left = ""
    private var spin = -1f
    fun set(p: Int, run: Boolean, speed: String, left: String) {
        percent = p; this.speed = speed; this.left = left
        // кольцо делает шаг с каждым отчётом: видно, что работа идёт, а видеочип не занят анимацией
        spin = if (run) (maxOf(spin, 0f) + 0.03f) % 1 else -1f
        contentDescription = "$p процентов. $left"
        invalidate()
    }
    override fun onDraw(c: Canvas) = HudArt.gauge(c, width.toFloat(), height.toFloat(), u, percent, spin, speed, left)
}

/** Приборы поверх видео в очках: рисунок обновляется, только когда меняются показания. */
class HudLayer(assets: AssetManager) {
    private val program = Program(assets, "caption.frag")
    private var page: Bitmap? = null
    private var tex: Tex? = null
    private var last: Any? = null
    private var at = 0L

    /** Перерисовка — когда пришёл новый s, но не чаще every мс; shift — насколько сдвинуть приборы к носу: так они висят ближе видео. */
    fun draw(s: Any, b: Glasses.Box, shift: Int, fbo: Int, every: Int, paint: (Canvas, Float, Float) -> Unit) {
        val k = minOf(1f, 1100f / b.w)
        val w = maxOf(2, (b.w * k).toInt())
        val h = maxOf(2, (b.h * k).toInt())
        val now = SystemClock.uptimeMillis()
        val fresh = page?.let { it.width != w || it.height != h } ?: true
        if (fresh || s !== last && now - at >= every) {
            if (fresh) { page?.recycle(); page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
            val p = page!!
            p.eraseColor(Color.TRANSPARENT)
            paint(Canvas(p), w.toFloat(), h.toFloat())
            val t = tex ?: newTex(0, 0)
            glBindTexture(GL_TEXTURE_2D, t.id)
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, p, 0)
            tex = Tex(t.id, w, h)
            last = s
            at = now
        }
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        program.draw(fbo, b.w, b.h, "uTex" to tex!!, x = b.x + shift, y = b.y)
        glDisable(GL_BLEND)
    }
}
