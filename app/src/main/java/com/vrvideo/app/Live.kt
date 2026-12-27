package com.vrvideo.app

/**
 * 3D прямо во время просмотра. Нейросеть считает глубину без остановки, но видео её не ждёт:
 * берётся последняя готовая глубина, а по цвету она подгоняется к текущему кадру.
 */
class Live(private val r: Renderer, private var net: DepthNet?) {
    private val n = DepthNet.SIZE
    private val post = DepthPost(n * n)
    private val cuts = SceneCut()
    private val read = Readback(n)
    private var ready: DepthKey? = null
    private var busy: DepthKey? = null
    private var spare: DepthKey? = null
    private var want = false // есть кадр, для которого глубину ещё не считали
    private var fresh = false // пришла новая глубина
    private var drawn = -1

    /** На паузе кадр тот же, но его надо перерисовать: досчиталась глубина или сдвинули силу. */
    fun stale(strength: Int) = fresh || strength != drawn || want && busy == null

    /** Два полных кадра рядом. */
    val out by lazy { minOf(1f, 1280f / r.srcW).let { k -> newTarget((r.srcW * k).toInt() * 2, (r.srcH * k).toInt()) } }

    /** Глубина панорамы; null — ещё не готова. */
    var deep: Tex? = null; private set

    /** Новый кадр видео. */
    fun frame(oes: Tex, st: FloatArray, strength: Int, new: Boolean) {
        want = want || new
        drawn = strength
        r.load(oes, st, 0)
        if (net == null) {
            want = false
            r.makeDepth()
            r.drawStereo(out.fbo, out.tex.w, out.tex.h, strength)
            return
        }
        val d = depth(r.source)
        // пока первой глубины нет, показываем плоский кадр
        if (d == null) r.flat(r.source, out) else r.drawStereo(out.fbo, out.tex.w, out.tex.h, strength, r.source, d)
    }

    /** Новый кадр панорамы: считается только глубина, раздвигает кадр уже шейдер вида. */
    fun pano(oes: Tex, st: FloatArray, strength: Int, new: Boolean) {
        want = want || new
        drawn = strength
        val g = r.loadGuide(oes, st)
        if (net == null) { want = false; deep = r.fastDepth(g) } else deep = depth(g)
    }

    private fun depth(from: Tex): Tex? {
        poll()
        fresh = false
        if (busy == null && want) {
            want = false
            val k = spare ?: DepthKey(newTarget(n, n), newTex(n, n, android.opengl.GLES30.GL_R16F))
            spare = null
            r.shrink(from, k.small)
            read.start(k.small)
            busy = k
        }
        return ready?.let { r.refine(from, it.small.tex, it.tex, it.small.tex, it.tex, 0f) }
    }

    /** Продвинуть расчёт; вызывается и между кадрами видео. */
    fun poll() {
        val k = busy ?: return
        val j = k.job
        if (j == null) {
            val px = read.get(false) ?: return
            k.job = net?.submit(px, post, cuts.isCut(luma(px, n)))
        } else if (j.isDone) {
            val depth = try { j.get() } catch (e: java.util.concurrent.ExecutionException) {
                // нейросеть сломалась посреди фильма — смотрим дальше с простой глубиной, а не вылетаем
                android.util.Log.e("VRVideo", "live", e)
                net = null; busy = null; fresh = true
                return
            }
            r.upload(k.tex, depth)
            k.job = null
            spare = ready
            ready = k
            fresh = true
            busy = null
        }
    }
}
