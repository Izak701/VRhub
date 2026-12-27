package com.vrvideo.app

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Контекст OpenGL без экрана. Выводит либо в кодировщик, либо в память. */
class Egl(encoder: Surface? = null) {
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val context: android.opengl.EGLContext
    private val surface: EGLSurface

    init {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "OpenGL недоступен" }
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, if (encoder != null) EGL14.EGL_WINDOW_BIT else EGL14.EGL_PBUFFER_BIT,
            if (encoder != null) 0x3142 /* EGL_RECORDABLE_ANDROID */ else EGL14.EGL_NONE, 1,
            EGL14.EGL_NONE
        )
        val cfg = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0) { "Нет подходящего режима OpenGL" }
        context = EGL14.eglCreateContext(
            display, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "Нужен OpenGL ES 3.0" }
        surface = if (encoder != null) EGL14.eglCreateWindowSurface(display, cfg[0], encoder, intArrayOf(EGL14.EGL_NONE), 0)
        else EGL14.eglCreatePbufferSurface(display, cfg[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "OpenGL не запустился" }
    }

    fun swap(ptsNs: Long) {
        EGLExt.eglPresentationTimeANDROID(display, surface, ptsNs)
        check(EGL14.eglSwapBuffers(display, surface)) { "Кодировщик не принял кадр" }
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, surface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
    }
}

class Tex(val id: Int, val w: Int, val h: Int, val target: Int = GL_TEXTURE_2D)
class Target(val tex: Tex, val fbo: Int)

fun newTex(w: Int, h: Int, format: Int = GL_RGBA8, target: Int = GL_TEXTURE_2D): Tex {
    val id = IntArray(1)
    glGenTextures(1, id, 0)
    glBindTexture(target, id[0])
    if (target == GL_TEXTURE_2D && w > 0) glTexStorage2D(target, 1, format, w, h)
    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
    glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
    glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
    glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    return Tex(id[0], w, h, target)
}

fun newTarget(w: Int, h: Int): Target {
    val t = newTex(w, h)
    val f = IntArray(1)
    glGenFramebuffers(1, f, 0)
    glBindFramebuffer(GL_FRAMEBUFFER, f[0])
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, t.id, 0)
    check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE) { "Не хватает видеопамяти" }
    return Target(t, f[0])
}

/** frag — имя файла в assets/gl или сразу текст шейдера. */
class Program(assets: AssetManager, frag: String, sampler: String = "sampler2D", ext: String = "") {
    private val id = glCreateProgram()
    private val loc = HashMap<String, Int>()

    init {
        fun read(n: String) = assets.open("gl/$n").bufferedReader().use { it.readText() }
        fun shader(type: Int, src: String): Int {
            val s = glCreateShader(type)
            glShaderSource(s, src)
            glCompileShader(s)
            val ok = IntArray(1)
            glGetShaderiv(s, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "$frag: " + glGetShaderInfoLog(s) }
            return s
        }
        glAttachShader(id, shader(GL_VERTEX_SHADER, read("quad.vert")))
        glAttachShader(id, shader(GL_FRAGMENT_SHADER, (if (frag.startsWith("#version")) frag else read(frag)).replace("SAMPLER", sampler).replace("//EXT", ext)))
        glLinkProgram(id)
        val ok = IntArray(1)
        glGetProgramiv(id, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "$frag: " + glGetProgramInfoLog(id) }
    }

    fun at(name: String) = loc.getOrPut(name) { glGetUniformLocation(id, name) }

    /** Нарисовать весь прямоугольник w×h в текстуру (или в кодировщик, если fbo = 0); x, y — отступ слева и снизу. */
    fun draw(fbo: Int, w: Int, h: Int, vararg tex: Pair<String, Tex>, x: Int = 0, y: Int = 0, uniforms: Program.() -> Unit = {}) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo)
        glViewport(x, y, w, h)
        glUseProgram(id)
        tex.forEachIndexed { i, (n, t) ->
            glActiveTexture(GL_TEXTURE0 + i)
            glBindTexture(t.target, t.id)
            glUniform1i(at(n), i)
        }
        uniforms()
        glDrawArrays(GL_TRIANGLES, 0, 3)
        glActiveTexture(GL_TEXTURE0)
    }
}

/** Все шаги обработки одного кадра. Работает только в потоке, где создан [Egl]. */
class Renderer(
    private val assets: AssetManager,
    val srcW: Int, val srcH: Int,
    private val net: DepthNet?,
    private val enhance: Enhance? = null // улучшать кадр перед созданием 3D
) {
    companion object {
        const val N = DepthNet.SIZE
        val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        private val FLIP = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        val FULL = floatArrayOf(0f, 0f, 1f, 1f)

        /** Вырез одного глаза из 3D-кадра. */
        fun crop(l: Layout, right: Boolean = false) = when (l) {
            Layout.SBS -> floatArrayOf(if (right) 0.5f else 0f, 0f, 0.5f, 1f)
            Layout.OU -> floatArrayOf(0f, if (right) 0f else 0.5f, 1f, 0.5f)
            Layout.MONO -> FULL
        }

        /** Ползунок 0..100 → наибольший сдвиг одного глаза в долях ширины. */
        fun shift(strength: Int) = 0.004f + 0.027f * strength / 100f
        private const val PLANE = 0.55f
    }

    private val ingestOes by lazy {
        Program(assets, "ingest.frag", "samplerExternalOES", "#extension GL_OES_EGL_image_external_essl3 : require")
    }
    private val ingest2d by lazy { Program(assets, "ingest.frag") }
    private val panoOes by lazy {
        Program(assets, "pano.frag", "samplerExternalOES", "#extension GL_OES_EGL_image_external_essl3 : require")
    }
    private val panoDeep by lazy {
        Program(assets, "pano.frag", "samplerExternalOES", "#extension GL_OES_EGL_image_external_essl3 : require\n#define DEEP")
    }
    private val pano2d by lazy { Program(assets, "pano.frag") }
    private val thumb by lazy { Program(assets, "thumb.frag") }
    private val fast by lazy { Program(assets, "fast.frag") }
    private val refineProgram by lazy { Program(assets, "refine.frag") }
    private val stereo by lazy { Program(assets, "stereo.frag") }

    private val src by lazy { newTarget(srcW, srcH) }
    private val small by lazy { newTarget(N, N) }
    private val tiny by lazy { newTarget(48, 48) }
    private val fastDepth by lazy { newTarget(128, 128) }
    private val rawDepth by lazy { newTex(N, N, GL_R16F) }
    private val fineDepth by lazy {
        val k = minOf(1f, 960f / maxOf(srcW, srcH))
        newTarget(maxOf(2, (srcW * k).toInt()), maxOf(2, (srcH * k).toInt()))
    }
    private var depth: Tex? = null

    private val floats: FloatBuffer = ByteBuffer.allocateDirect(N * N * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun freeSource() {
        glDeleteFramebuffers(1, intArrayOf(src.fbo), 0)
        glDeleteTextures(1, intArrayOf(src.tex.id), 0)
    }

    /** Кадр декодера сразу в кодировщик: вырез одного глаза и выпрямление (lens, градусы). */
    fun direct(oes: Tex, st: FloatArray, rot: Int, crop: FloatArray, w: Int, h: Int, lens: Float, fbo: Int = 0, x: Int = 0, y: Int = 0) =
        ingest(ingestOes, oes, st, rot, crop, fbo, w, h, lens, x, y)

    /** Кадр декодера → плоский вид из панорамы, сразу в кодировщик. */
    fun panoDirect(oes: Tex, st: FloatArray, rot: Int, l: Layout, p: Proj, look: Look, w: Int, h: Int, turn: FloatArray = Head.of(look), fbo: Int = 0, x: Int = 0, y: Int = 0, right: Boolean = false) =
        pano(panoOes, oes, st, rot, l, p, look, fbo, w, h, turn, x, y, right)

    /** То же для одного глаза с 3D на лету: d — глубина всей панорамы. */
    fun panoLive(oes: Tex, st: FloatArray, d: Tex, strength: Int, p: Proj, look: Look, b: Glasses.Box, turn: FloatArray, fbo: Int, right: Boolean) =
        panoDeep.draw(fbo, b.w, b.h, "uTex" to oes, "uDepth" to d, x = b.x, y = b.y) {
            view(this, st, 0, Layout.MONO, p, look, b.w, b.h, turn, false)
            // на плоском кадре сдвиг считается от ширины; здесь ширине отвечает поле зрения около 90°
            glUniform1f(at("uShift"), (if (right) 1 else -1) * shift(strength) * (Math.PI / 2).toFloat())
            glUniform1f(at("uPlane"), PLANE)
        }

    private fun pano(g: Program, t: Tex, st: FloatArray, rot: Int, l: Layout, p: Proj, look: Look, fbo: Int, w: Int, h: Int, turn: FloatArray = Head.of(look), x: Int = 0, y: Int = 0, right: Boolean = false) =
        g.draw(fbo, w, h, "uTex" to t, x = x, y = y) { view(this, st, rot, l, p, look, w, h, turn, right) }

    private fun view(g: Program, st: FloatArray, rot: Int, l: Layout, p: Proj, look: Look, w: Int, h: Int, turn: FloatArray, right: Boolean) =
        g.run {
            val tan = kotlin.math.tan(Math.toRadians(look.fov / 2.0)).toFloat()
            glUniformMatrix4fv(at("uSt"), 1, false, st, 0)
            glUniform1i(at("uRot"), rot)
            glUniform4fv(at("uCrop"), 1, crop(l, right), 0)
            glUniform2f(at("uHalf"), 0.5f / srcW, 0.5f / srcH)
            glUniform2f(at("uTan"), tan, tan * h / w)
            glUniformMatrix3fv(at("uTurn"), 1, true, turn, 0) // true: матрица по строкам
            glUniform1i(at("uFish"), if (p == Proj.FISH) 1 else 0)
            glUniform1i(at("uCube"), if (p == Proj.EAC) 1 else 0)
            glUniform1f(at("uSpan"), Math.toRadians((if (p == Proj.FISH) look.lens else p.span.toFloat()).toDouble()).toFloat())
        }

    fun load(oes: Tex, st: FloatArray, rot: Int, to: Target = src) {
        val e = enhance ?: return ingest(ingestOes, oes, st, rot, FULL, to.fbo, srcW, srcH)
        ingest(ingestOes, oes, st, rot, FULL, e.source.fbo, srcW, srcH)
        e.run(to.fbo)
    }

    fun load(b: Bitmap) {
        val t = newTex(0, 0)
        val rgba = if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, rgba, 0)
        ingest(ingest2d, t, FLIP, 0, FULL, src.fbo, srcW, srcH)
        glDeleteTextures(1, intArrayOf(t.id), 0)
    }

    private fun ingest(p: Program, t: Tex, st: FloatArray, rot: Int, crop: FloatArray, fbo: Int, w: Int, h: Int, lens: Float = 0f, x: Int = 0, y: Int = 0) =
        p.draw(fbo, w, h, "uTex" to t, x = x, y = y) {
            glUniformMatrix4fv(at("uSt"), 1, false, st, 0)
            glUniform1i(at("uRot"), rot)
            glUniform4fv(at("uCrop"), 1, crop, 0)
            glUniform1f(at("uLens"), Math.toRadians(lens.toDouble()).toFloat())
            glUniform2f(at("uSide"), w.toFloat() / minOf(w, h), h.toFloat() / minOf(w, h))
        }

    /** Уменьшенная копия для нейросети. */
    fun shrink(from: Tex, to: Target) =
        thumb.draw(to.fbo, N, N, "uSrc" to from) { glUniform2f(at("uCell"), 1f / N, 1f / N) }

    /** Глубина загруженного кадра сразу: режим «Быстро» и просмотр одного кадра. */
    fun makeDepth() {
        shrink(src.tex, small)
        if (net == null) {
            depth = simple()
            return
        }
        val b = ByteBuffer.allocateDirect(N * N * 4)
        glBindFramebuffer(GL_FRAMEBUFFER, small.fbo)
        glReadPixels(0, 0, N, N, GL_RGBA, GL_UNSIGNED_BYTE, b)
        val px = ByteArray(N * N * 4).also { b.get(it) }
        upload(rawDepth, net.submit(px, DepthPost(N * N), true).get())
        depth = refine(src.tex, small.tex, rawDepth, small.tex, rawDepth, 0f)
    }

    private fun simple(): Tex {
        thumb.draw(tiny.fbo, 48, 48, "uSrc" to small.tex) { glUniform2f(at("uCell"), 1f / 48, 1f / 48) }
        fast.draw(fastDepth.fbo, 128, 128, "uThumb" to tiny.tex)
        return fastDepth.tex
    }

    /** Условная глубина режима «Быстро». */
    fun fastDepth(from: Tex): Tex { shrink(from, small); return simple() }

    private val guide by lazy { val k = minOf(1f, 1280f / maxOf(srcW, srcH)); newTarget(maxOf(2, (srcW * k).toInt()), maxOf(2, (srcH * k).toInt())) }

    /** Уменьшенный кадр панорамы: для глубины хватает, а большие кадры не копируются целиком. */
    fun loadGuide(oes: Tex, st: FloatArray): Tex {
        ingest(ingestOes, oes, st, 0, FULL, guide.fbo, guide.tex.w, guide.tex.h)
        return guide.tex
    }

    fun upload(t: Tex, d: FloatArray) {
        floats.clear()
        floats.put(d).flip()
        glBindTexture(GL_TEXTURE_2D, t.id)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4)
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, N, N, GL_RED, GL_FLOAT, floats)
    }

    /** Точная глубина кадра по опорным до (A) и после (B). */
    fun refine(frame: Tex, thumbA: Tex, depthA: Tex, thumbB: Tex, depthB: Tex, mix: Float): Tex {
        refineProgram.draw(
            fineDepth.fbo, fineDepth.tex.w, fineDepth.tex.h,
            "uSrc" to frame, "uThumbA" to thumbA, "uDepthA" to depthA, "uThumbB" to thumbB, "uDepthB" to depthB
        ) {
            glUniform1f(at("uMix"), mix)
            glUniform2f(at("uCell"), 1f / N, 1f / N)
        }
        return fineDepth.tex
    }

    /** Нарисовать пару ракурсов рядом. */
    fun drawStereo(fbo: Int, w: Int, h: Int, strength: Int, frame: Tex = src.tex, d: Tex = depth!!) =
        stereo.draw(fbo, w, h, "uSrc" to frame, "uDepth" to d) {
            glUniform1f(at("uShift"), shift(strength))
            glUniform1f(at("uPlane"), PLANE)
        }

    /** Кадр, загруженный последним. */
    val source: Tex get() = src.tex

    /** Один и тот же кадр обоим глазам. */
    fun flat(t: Tex, to: Target) {
        for (e in 0..1) ingest(ingest2d, t, IDENTITY, 0, FULL, to.fbo, to.tex.w / 2, to.tex.h, x = e * to.tex.w / 2)
    }

    /** Показать часть готовой картинки. */
    fun show(t: Tex, crop: FloatArray, b: Glasses.Box, fbo: Int) = ingest(ingest2d, t, IDENTITY, 0, crop, fbo, b.w, b.h, x = b.x, y = b.y)

    private val lensProgram by lazy { Program(assets, "lens.frag") }

    /** Поправка на линзы: готовый экран page → настоящий экран. */
    fun lens(page: Tex, gap: Float, k: Float) = lensProgram.draw(0, page.w, page.h, "uTex" to page) {
        glUniform2f(at("uSize"), page.w.toFloat(), page.h.toFloat())
        glUniform1f(at("uGap"), gap)
        glUniform1f(at("uK"), k)
    }

    /** То же, но в картинку для просмотра. */
    fun stereoBitmap(w: Int, h: Int, strength: Int) = bitmap(w, h) { drawStereo(it, w, h, strength) }

    fun panoBitmap(w: Int, h: Int, l: Layout, p: Proj, look: Look) =
        bitmap(w, h) { pano(pano2d, src.tex, IDENTITY, 0, l, p, look, it, w, h) }

    fun flatBitmap(w: Int, h: Int, l: Layout, lens: Float) =
        bitmap(w, h) { ingest(ingest2d, src.tex, IDENTITY, 0, crop(l), it, w, h, lens) }

    private fun bitmap(w: Int, h: Int, draw: (fbo: Int) -> Unit): Bitmap {
        val t = newTarget(w, h)
        draw(t.fbo)
        // картинка в памяти идёт сверху вниз, кадр OpenGL — снизу вверх
        val f = newTarget(w, h)
        ingest(ingest2d, t.tex, FLIP, 0, FULL, f.fbo, w, h)
        val b = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, b)
        for (x in listOf(t, f)) {
            glDeleteFramebuffers(1, intArrayOf(x.fbo), 0)
            glDeleteTextures(1, intArrayOf(x.tex.id), 0)
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(b) }
    }
}

fun oesTex() = newTex(0, 0, target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
