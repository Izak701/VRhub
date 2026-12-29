package com.vrvideo.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log

/** Кадр «было / стало» до запуска. Считает в своём потоке теми же шейдерами, что и конвертация. */
class Preview(private val c: Context) {
    class Params(val toVr: Boolean, val ai: Boolean, val full: Boolean, val strength: Int, val layout: Layout, val srcHalf: Boolean,
                 val proj: Proj, val look: Look)

    private val thread = HandlerThread("preview").apply { start() }
    private val h = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private var r: MediaMetadataRetriever? = null
    private var info: VideoInfo? = null
    private var egl: Egl? = null
    private var gl: Renderer? = null
    private var net: DepthNet? = null
    private var source: Bitmap? = null
    private var sourceUs = -1L
    private var depthFor = ""
    @Volatile private var wanted = 0

    fun open(uri: Uri, done: (VideoInfo?, Detected?, String) -> Unit) {
        wanted++
        h.post {
            try {
                close()
                val i = VideoInfo.read(c, uri)
                info = i
                val m = MediaMetadataRetriever().apply { source(c, uri) }
                r = m
                val d = runCatching { VideoInfo.detect(c, uri, m, i) }.getOrNull()
                main.post { done(i, d, "") }
            } catch (e: Exception) {
                Log.e("VRVideo", "open", e)
                val text = e.message?.takeIf { it.any { c -> c in 'а'..'я' } } ?: if (Source.net(uri)) "Сайт не даёт открыть это видео напрямую. Скачайте его в Kino и откройте файл" else "Не удалось открыть это видео"
                main.post { done(null, null, text) }
            }
        }
    }

    /** Старые запросы пропускаются: важен только последний. */
    fun render(us: Long, p: Params, done: (before: Bitmap?, after: Bitmap?, error: String) -> Unit) {
        val my = ++wanted
        h.post {
            if (my != wanted) return@post
            try {
                val i = info ?: return@post
                val pano = !p.toVr && p.proj != Proj.FLAT
                // из панорамы видна малая часть — кадр нужен крупнее
                val max = if (pano) minOf(2880, maxOf(960, i.w, i.h)) else 960
                if (us != sourceUs || max != sourceMax) {
                    source = VideoInfo.frame(r!!, us, max) ?: error("Не удалось получить кадр")
                    sourceUs = us
                    sourceMax = max
                    panoReady = false
                    depthFor = ""
                }
                val s = source!!
                val after = if (p.toVr) toVr(s, i, p) else if (pano) fromPano(s, p) else to2D(s, p)
                if (my == wanted) main.post { done(s, after, "") }
            } catch (e: Throwable) {
                Log.e("VRVideo", "preview", e)
                main.post { done(source, null, e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun toVr(s: Bitmap, i: VideoInfo, p: Params): Bitmap {
        val key = "$sourceUs/${p.ai}"
        if (key != depthFor) {
            if (egl == null) egl = Egl()
            val k = 960f / maxOf(i.w, i.h)
            if (p.ai && net == null) net = DepthNet(c)
            if (gl == null || glAi != p.ai) {
                // прежние текстуры живут до закрытия просмотра — их не больше двух наборов
                gl = sets.getOrPut(p.ai) {
                    Renderer(c.assets, maxOf(2, (i.w * k).toInt()), maxOf(2, (i.h * k).toInt()), if (p.ai) net else null)
                }
                glAi = p.ai
            }
            gl!!.load(s)
            gl!!.makeDepth()
            depthFor = key
        }
        val g = gl!!
        return if (p.full) g.stereoBitmap(g.srcW * 2, g.srcH, p.strength) else g.stereoBitmap(g.srcW, g.srcH, p.strength)
    }

    private var sourceMax = 0
    private var pano: Renderer? = null
    private var panoReady = false

    private fun fromPano(s: Bitmap, p: Params) = loaded(s).panoBitmap(960, 540, p.layout, p.proj, p.look)

    /** Кадр, загруженный в видеопамять; повторно не грузится, пока не сменится. */
    private fun loaded(s: Bitmap): Renderer {
        if (egl == null) egl = Egl()
        val old = pano
        val g = if (old != null && old.srcW == s.width && old.srcH == s.height) old
        else Renderer(c.assets, s.width, s.height, null).also { old?.freeSource(); pano = it; panoReady = false }
        if (!panoReady) { g.load(s); panoReady = true }
        return g
    }

    private var glAi = false
    private val sets = HashMap<Boolean, Renderer>()

    private fun to2D(s: Bitmap, p: Params): Bitmap {
        val b = eye(s, p)
        return if (p.look.lens > 0f) loaded(s).flatBitmap(b.width, b.height, p.layout, p.look.lens) else b
    }

    /** Кадр левого глаза в правильных пропорциях. */
    private fun eye(s: Bitmap, p: Params): Bitmap {
        val b = when (p.layout) {
            Layout.SBS -> Bitmap.createBitmap(s, 0, 0, s.width / 2, s.height)
            Layout.OU -> Bitmap.createBitmap(s, 0, 0, s.width, s.height / 2)
            Layout.MONO -> return s
        }
        return if (p.proj == Proj.FLAT && p.srcHalf) Bitmap.createScaledBitmap(b, s.width, s.height, true) else b
    }

    /** Подобрать выпрямление по нескольким кадрам. Ответ null — прямых линий не нашлось. */
    fun guessLens(p: Params, done: (Float?) -> Unit) = h.post {
        val a = runCatching {
            val i = info ?: return@post
            val frames = listOf(0.15, 0.3, 0.45, 0.6, 0.75, 0.9).mapNotNull { k ->
                val b = eye(VideoInfo.frame(r!!, (i.durUs * k).toLong(), 960) ?: return@mapNotNull null, p)
                // «рыбий глаз» — круг, поэтому кадр глаза приводим к квадрату
                val z = 480f / maxOf(b.width, b.height)
                val w = if (p.proj == Proj.FISH) 480 else (b.width * z).toInt()
                val g = if (p.proj == Proj.FISH) 480 else (b.height * z).toInt()
                Straight.Gray(VideoInfo.gray(Bitmap.createScaledBitmap(b, w, g, true)), w, g)
            }
            Straight.guess(frames, p.proj == Proj.FISH)
        }.onFailure { Log.e("VRVideo", "lens", it) }.getOrNull()
        main.post { done(if (a != null && p.proj == Proj.FISH) a * 2 else a) }
    }

    /** Освободить видеочип и память перед конвертацией. */
    fun sleep() {
        wanted++
        h.post { freeGl() }
    }

    private fun freeGl() {
        net?.close(); net = null
        sets.clear(); gl = null
        pano = null; panoReady = false
        egl?.release(); egl = null
        depthFor = ""
    }

    private fun close() {
        freeGl()
        runCatching { r?.release() }
        r = null
        info = null
        source = null
        sourceUs = -1
    }

    fun quit() {
        wanted++
        h.post { close(); thread.quitSafely() }
    }
}
