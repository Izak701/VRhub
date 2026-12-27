package com.vrvideo.app

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/** Выбор видео прямо в очках: недавние, все и папки телефона. Управление только с геймпада или пульта. */
class LibraryActivity : Activity(), Choreographer.FrameCallback {
    private class Video(val uri: Uri, val name: String, val note: String, val folder: String)

    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private val preview by lazy { Preview(applicationContext) }
    private lateinit var gl: GLSurfaceView
    private var all = emptyList<Video>()
    private var tabs = emptyList<Pair<String, List<Video>>>()
    private var tab = 0
    private var at = 0
    private var message = ""
    private var opening = false
    private val thumbs = object : LinkedHashMap<Uri, Bitmap?>(64, 0.75f, true) {
        override fun removeEldestEntry(e: Map.Entry<Uri, Bitmap?>) = size > 60 // десять экранов, дальше загрузятся заново
    }
    private val loader = Executors.newSingleThreadExecutor()
    @Volatile private var state: LibraryState? = null
    @Volatile private var eyes = Profile(100f, Glasses.GAP, 30f, 50)
    private val steps = Stepper()
    private var x = 0f
    private var y = 0f

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        gl = GLSurfaceView(this)
        gl.setEGLContextClientVersion(3)
        gl.setRenderer(Screen())
        gl.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        setContentView(gl)
        if (b == null && !allowed()) requestPermissions(arrayOf(need), 1)
    }

    private val need = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
    private fun allowed() = checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(code: Int, p: Array<String>, r: IntArray) = load()

    override fun onResume() {
        super.onResume()
        immersive()
        gl.onResume()
        Profiles.load(prefs, Profiles.chosen(prefs, false))?.let { eyes = it }
        x = 0f; y = 0f
        steps.reset()
        opening = false
        message = ""
        load()
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onPause() {
        Choreographer.getInstance().removeFrameCallback(this)
        gl.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        loader.shutdownNow()
        preview.quit()
        super.onDestroy()
    }

    // ---------- список ----------

    private fun load() = loader.execute {
        val found = ArrayList<Video>()
        val v = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION, MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
        runCatching { // без разрешения видны только видео, сделанные самим приложением
            contentResolver.query(v, columns, null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")?.use {
                while (it.moveToNext()) found += Video(
                    ContentUris.withAppendedId(v, it.getLong(0)), it.getString(1) ?: "Видео", HudArt.clock(it.getInt(2)), it.getString(3) ?: "Без папки"
                )
            }
        }
        val recent = History.list(this).map { h ->
            Video(Uri.parse(h.uri), h.name, if (h.at > 0) "${HudArt.clock(h.at)} из ${HudArt.clock(h.length)}" else "просмотрено", "")
        }
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val old = tabs.getOrNull(tab)?.first
            val uri = list().getOrNull(at)?.uri
            all = found
            tabs = listOf("НЕДАВНИЕ" to recent, "ВСЕ ВИДЕО" to all).filter { it.second.isNotEmpty() } +
                all.groupBy { it.folder }.toList().sortedBy { it.first.lowercase() }.map { it.first.uppercase() to it.second }
            tab = maxOf(0, tabs.indexOfFirst { it.first == old })
            at = maxOf(0, list().indexOfFirst { it.uri == uri })
            draw()
        }
    }

    private fun list() = tabs.getOrNull(tab)?.second ?: emptyList()

    private fun draw() {
        val l = list()
        val from = HudArt.firstShown(at, l.size)
        val seen = l.subList(from, minOf(l.size, from + HudArt.CELLS))
        for (v in seen) if (v.uri !in thumbs) {
            thumbs[v.uri] = null
            loader.execute {
                val t = runCatching { contentResolver.loadThumbnail(v.uri, Size(320, 180), null) }.getOrNull() ?: return@execute
                // аппаратную картинку на обычном Canvas не нарисовать
                val soft = t.copy(Bitmap.Config.ARGB_8888, false)
                runOnUiThread { if (!isDestroyed) { thumbs[v.uri] = soft; draw() } }
            }
        }
        val power = Telemetry.read(this)
        state = LibraryState(
            Telemetry.time(), power.battery, tabs.getOrNull(tab)?.first ?: if (allowed()) "ВИДЕО НЕ НАЙДЕНЫ" else "НЕТ ДОСТУПА К ВИДЕО", tabs.size > 1,
            seen.map { LibraryState.Cell(it.name, it.note, thumbs[it.uri]) }, at - from, at, l.size, message
        )
        gl.requestRender()
    }

    private fun move(dx: Int, dy: Int) {
        if (opening) return
        message = ""
        val to = at + dx + dy * HudArt.COLS
        // вниз из предпоследнего ряда можно и тогда, когда прямо под видео пусто
        val last = list().size - 1
        at = if (dy > 0 && at / HudArt.COLS < last / HudArt.COLS) minOf(to, last) else if (to in list().indices) to else at
        draw()
    }

    private fun turn(d: Int) {
        if (opening || tabs.isEmpty()) return
        message = ""
        tab = (tab + d + tabs.size) % tabs.size
        at = 0
        draw()
    }

    private fun open() {
        val v = list().getOrNull(at) ?: return
        if (opening) return
        opening = true
        message = "ОТКРЫВАЮ"
        draw()
        preview.open(v.uri) { i, d, err ->
            if (isDestroyed || isFinishing) return@open
            if (i == null) { opening = false; message = err; draw(); return@open }
            preview.sleep()
            // обычное видео сразу идёт в 3D на лету, готовое 3D и панорамы — как есть
            val proj = d?.proj ?: Proj.FLAT
            val p = Preview.Params(
                d == null, prefs.getBoolean("ai", true), false, prefs.getInt("strength", 50), d?.layout ?: Layout.MONO, d?.half ?: false,
                proj, Look(0f, 0f, 90f, if (proj == Proj.FISH) 190f else 0f)
            )
            PlayerActivity.open(this, v.uri, i, p, null, vr = true)
        }
    }

    // ---------- управление ----------

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK) return super.onGenericMotionEvent(e)
        x = listOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Z, MotionEvent.AXIS_HAT_X).map { e.getAxisValue(it) }.maxBy { abs(it) }
        y = listOf(MotionEvent.AXIS_Y, MotionEvent.AXIS_RZ, MotionEvent.AXIS_HAT_Y).map { e.getAxisValue(it) }.maxBy { abs(it) }
        return true
    }

    override fun doFrame(now: Long) {
        if (steps.step(maxOf(abs(x), abs(y)), now / 1_000_000)) if (abs(x) > abs(y)) move(if (x > 0) 1 else -1, 0) else move(0, if (y > 0) 1 else -1)
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val once = down && e.repeatCount == 0
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) move(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) move(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> if (down) move(0, -1)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) move(0, 1)
            KeyEvent.KEYCODE_BUTTON_L1 -> if (once) turn(-1)
            KeyEvent.KEYCODE_BUTTON_R1 -> if (once) turn(1)
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (once) open()
            KeyEvent.KEYCODE_BUTTON_B -> if (once) finish()
            else -> return super.dispatchKeyEvent(e)
        }
        return true
    }

    // ---------- рисование ----------

    private inner class Screen : GLSurfaceView.Renderer {
        private lateinit var r: Renderer
        private lateinit var layer: HudLayer
        private var page: Target? = null
        private var vw = 1
        private var vh = 1

        override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) { r = Renderer(assets, 16, 9, null); layer = HudLayer(assets); page = null }

        override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
            vw = w; vh = h
            page?.let { GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0); GLES30.glDeleteTextures(1, intArrayOf(it.tex.id), 0) }
            page = newTarget(w, h)
        }

        override fun onDrawFrame(g: GL10?) {
            val to = page ?: return
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, to.fbo)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val s = state
            val a = eyes
            val dpmm = resources.displayMetrics.xdpi / 25.4f
            if (s != null) Glasses.place(vw, vh, dpmm, 16f / 9, a.gap, a.size).forEachIndexed { e, b ->
                layer.draw(s, Glasses.seen(b, e * vw / 2, (e + 1) * vw / 2, vh), 0, to.fbo, 0) { c, w, h -> HudArt.library(c, w, h, s) }
            }
            r.lens(to.tex, minOf(a.gap * dpmm, vw * 0.75f), a.optics / 100 * 0.5f)
        }
    }
}
