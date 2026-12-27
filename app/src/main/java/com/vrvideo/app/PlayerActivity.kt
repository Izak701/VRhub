package com.vrvideo.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Log
import android.app.AlertDialog
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.hypot

/** Весь экран без системных полос. */
fun Activity.immersive() {
    @Suppress("DEPRECATION")
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
        View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
}

/** Просмотр VR-видео на экране телефона: вид поворачивают пальцем, джойстиком или самим телефоном. */
class PlayerActivity : Activity(), SensorEventListener, Choreographer.FrameCallback {
    companion object {
        /** subs — файл с субтитрами или null; p.toVr — обычное видео, 3D делается на лету. */
        fun open(c: Activity, uri: Uri, i: VideoInfo, p: Preview.Params, subs: String?, round: Boolean = p.layout == Layout.MONO && p.proj != Proj.FLAT, vr: Boolean = false) = c.startActivity(
            Intent(c, PlayerActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("w", i.w).putExtra("h", i.h).putExtra("half", p.srcHalf)
                .putExtra("layout", (if (p.toVr) Layout.MONO else p.layout).name).putExtra("proj", (if (p.toVr && !round) Proj.FLAT else p.proj).name)
                .putExtra("fov", p.look.fov.toInt()).putExtra("lens", if (p.toVr && !round) 0f else p.look.lens)
                .putExtra("live", p.toVr).putExtra("glasses", p.toVr || vr).putExtra("vr", vr).putExtra("ai", p.ai).putExtra("strength", p.strength)
                .putExtra("name", i.name).putExtra("subs", subs)
        )
        /** Готовое видео: 3D открывается двумя кадрами, как для очков, остальное — обычным кадром. */
        fun openResult(c: Activity, uri: Uri, w: Int, h: Int, sbs: Boolean, half: Boolean, name: String) = c.startActivity(
            Intent(c, PlayerActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("w", w).putExtra("h", h).putExtra("half", half).putExtra("glasses", sbs).putExtra("name", name)
                .putExtra("layout", (if (sbs) Layout.SBS else Layout.MONO).name).putExtra("proj", Proj.FLAT.name)
        )
        private const val DEAD = 0.15f // люфт стика
    }

    private val layout by lazy { Layout.valueOf(intent.getStringExtra("layout")!!) }
    @Volatile private var proj = Proj.FLAT
    /** Виды, которые можно выбрать при просмотре; первым — тот, с которым открыли. */
    private val views by lazy { listOf(Proj.valueOf(intent.getStringExtra("proj")!!), Proj.FLAT, Proj.P180, Proj.P360).distinct() }
    private val lens by lazy { intent.getFloatExtra("lens", 0f) }
    /** У «рыбьего глаза» lens — угол объектива, у плоского кадра — выпрямление; к чужому виду не относится. */
    private fun lens(p: Proj) = if (p == views[0]) lens else 0f
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private var profile = 1
    private val vr by lazy { intent.getBooleanExtra("vr", false) } // открыли из библиотеки в очках, туда и возвращаемся
    private val head by lazy { Head(proj.span != 360) }
    private val pano get() = proj != Proj.FLAT
    @Volatile private var live = false // 3D на лету
    @Volatile private var strength = 50
    @Volatile private var optics = 30f // поправка на линзы, %
    @Volatile private var subs: Subs? = null
    @Volatile private var subsOn = true
    @Volatile private var clockUs = 0L // текущее время видео для субтитров
    @Volatile private var net: DepthNet? = null
    @Volatile private var fov = 90f
    @Volatile private var glasses = false // свой кадр для каждого глаза
    @Volatile private var gap = Glasses.GAP
    @Volatile private var size = 100f

    private lateinit var gl: GLSurfaceView
    private lateinit var bar: View
    private lateinit var seek: SeekBar
    private var player: MediaPlayer? = null
    private var ready = false
    private var resumeAt = 0
    private var playing = true // хочет ли зритель, чтобы видео шло
    private var gyro = false
    private var has = false // есть ли датчик поворота
    private var hideAt = 0L
    private var dragging = false
    private var shown = false

    // приборы в очках: видны только после нажатия
    @Volatile private var hud: HudState? = null
    private var hudUntil = 0L
    private var hudText = ""
    private var hudTextUntil = 0L
    private var hudAt = 0L
    private var menuRow = -1 // выбранная строка меню; -1 — меню закрыто
    private var stepAt = 0L
    private var loading = false
    private var longPress = true // отпускание кнопки, нажатой ещё на прошлом экране, не считаем
    private var power = Telemetry(100, 0f)

    // через неё Android передаёт нажатия кнопок гарнитуры, проводной и Bluetooth
    private lateinit var session: MediaSession
    private val unplugged = object : BroadcastReceiver() { // наушники отключили — не играть вслух
        override fun onReceive(c: Context, i: Intent) { if (playing) toggle() }
    }

    // стики и курки: положение запоминаем, а вид двигаем каждый кадр
    private var leftX = 0f // левый стик — перемотка, а с зажатой кнопкой стика — масштаб
    private var leftY = 0f
    private var squeeze = false
    @Volatile private var near = 1f // приближение плоского видео на обычном экране
    private var rightX = 0f // правый — всё остальное
    private var rightY = 0f
    private var hatX = 0f
    private var hatY = 0f
    private val steps = Stepper()
    private var scrub = -1f // куда мотаем, мс; -1 — не мотаем
    private var scrubAt = 0L
    private var scrubReady = false
    private var zoom = 0f
    private var lastFrame = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val w = intent.getIntExtra("w", 16)
        val h = intent.getIntExtra("h", 9)
        fov = intent.getIntExtra("fov", 90).toFloat()
        glasses = b?.getBoolean("glasses") ?: intent.getBooleanExtra("glasses", false)
        proj = b?.getString("proj")?.let { Proj.valueOf(it) } ?: views[0]
        live = b?.getBoolean("live") ?: intent.getBooleanExtra("live", false)
        gap = prefs.getFloat("gap", Glasses.GAP)
        size = prefs.getFloat("size", 100f)
        optics = prefs.getFloat("optics", 30f)
        val asked = intent.getIntExtra("strength", 50)
        strength = asked
        takeProfile()
        // силу 3D на главном экране сдвинули после прошлого просмотра — она новее, чем в профиле
        if (intent.hasExtra("strength") && asked != prefs.getInt("strengthSeen", -1)) {
            strength = asked
            prefs.edit().putInt("strengthSeen", asked).apply()
        }
        subs = intent.getStringExtra("subs")?.let { f -> runCatching { Subs.parse(java.io.File(f).readBytes()) }.getOrNull() }
        // нейросеть загружается в фоне: в первый раз она распаковывается около секунды, а при нехватке места не загрузится вовсе
        val wantLive = live
        if (live && intent.getBooleanExtra("ai", true)) live = false
        orient()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.player)
        dress(findViewById(R.id.bar))
        bar = findViewById(R.id.bar)
        seek = findViewById(R.id.seek)
        gl = GLSurfaceView(this)
        gl.setEGLContextClientVersion(3)
        gl.preserveEGLContextOnPause = true
        gl.setRenderer(Screen(w, h))
        val box = findViewById<FrameLayout>(R.id.box)
        box.addView(gl, FrameLayout.LayoutParams(-1, -1, android.view.Gravity.CENTER))
        findViewById<View>(R.id.glasses).apply {
            isSelected = glasses
            setOnClickListener { setGlasses(!glasses); touchBar() }
        }
        findViewById<View>(R.id.profileBtn).setOnClickListener { setProfile(1); touchBar() }
        findViewById<View>(R.id.viewBtn).setOnClickListener { setView(1); touchBar() }
        findViewById<View>(R.id.liveBtn).setOnClickListener { setLive(!live); touchBar() }
        for (id in listOf(R.id.sizeBar, R.id.gapBar, R.id.opticsBar, R.id.strengthBar)) findViewById<SeekBar>(id).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                if (!user) return
                when (id) {
                    R.id.sizeBar -> size = Glasses.SIZES.start + p
                    R.id.gapBar -> gap = Glasses.GAPS.start + p
                    R.id.opticsBar -> optics = p.toFloat()
                    else -> strength = p
                }
                eyeBars()
                touchBar()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        eyeBars()
        touch(box)
        findViewById<View>(R.id.play).setOnClickListener { toggle() }
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        findViewById<View>(R.id.centerView).setOnClickListener { head.center(); touchBar() }
        findViewById<View>(R.id.keys).setOnClickListener { keys() }
        val sensors = getSystemService(SensorManager::class.java)
        has = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
        findViewById<View>(R.id.gyro).apply {
            setOnClickListener { setGyro(!gyro); touchBar() }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) { clock(p); touchBar() } }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; seekTo(s.progress); touchBar() }
        })
        findViewById<View>(R.id.subsBtn).apply {
            visibility = if (subs != null) View.VISIBLE else View.GONE
            isSelected = true
            setOnClickListener { subsOn = !subsOn; isSelected = subsOn; touchBar() }
        }
        resumeAt = b?.getInt("at") ?: History.find(this, intent.data.toString())?.at ?: 0
        session = MediaSession(this, "VR Видео")
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { if (!playing) toggle() }
            override fun onPause() { if (playing) toggle() }
            override fun onStop() { if (playing) toggle() }
            override fun onSkipToNext() = skip(10_000)
            override fun onSkipToPrevious() = skip(-10_000)
            override fun onFastForward() = skip(10_000)
            override fun onRewind() = skip(-10_000)
            override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
        })
        registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        gyro = pano && has && prefs.getBoolean("gyro", true)
        eyeBars()
        if (wantLive && !live) setLive(true)
        hideBar() // просмотр начинается с чистого экрана
    }

    /** Пропорции одного кадра. */
    private fun shape(): Pair<Int, Int> {
        val w = intent.getIntExtra("w", 16)
        val h = intent.getIntExtra("h", 9)
        return when { layout == Layout.MONO || intent.getBooleanExtra("half", false) -> w to h; layout == Layout.SBS -> w / 2 to h; else -> w to h / 2 }
    }

    private fun orient() {
        val (w, h) = shape()
        requestedOrientation = if (!pano && !glasses && h > w) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    /** Взять настройки профиля; пустой профиль начинается с того, что стоит сейчас. */
    private fun takeProfile() {
        profile = Profiles.chosen(prefs, pano)
        Profiles.load(prefs, profile)?.let { size = it.size; gap = it.gap; optics = it.optics; strength = it.strength }
    }

    private fun keepProfile() = Profiles.save(prefs, profile, Profile(size, gap, optics, strength))

    private fun setProfile(step: Int) {
        keepProfile()
        Profiles.choose(prefs, pano, (profile - 1 + step + Profiles.COUNT) % Profiles.COUNT + 1)
        takeProfile()
        eyeBars()
    }

    private fun setGlasses(on: Boolean) {
        glasses = on
        findViewById<View>(R.id.glasses).isSelected = on
        if (!pano) orient()
        eyeBars()
    }

    /** Другой вид на то же видео: плоский, 180° или 360°. */
    private fun setView(step: Int) {
        keepProfile()
        proj = views[(views.indexOf(proj) + step + views.size) % views.size]
        takeProfile()
        head.limit = proj.span != 360
        head.center()
        orient()
        setGyro(pano && has && prefs.getBoolean("gyro", true))
        eyeBars()
    }

    /** 3D на лету — для любого видео с одним кадром, в том числе для панорам. */
    private fun setLive(on: Boolean) {
        if (on && !glasses) setGlasses(true)
        if (!on || net != null || !intent.getBooleanExtra("ai", true)) { live = on; eyeBars(); return }
        if (loading) return
        loading = true
        kotlin.concurrent.thread { // нейросеть загружается не мгновенно, видео тем временем идёт
            val n = runCatching { DepthNet(this) }.onFailure { Log.e("VRVideo", "net", it) }.getOrNull()
            runOnUiThread {
                loading = false
                if (isDestroyed) { n?.close(); return@runOnUiThread }
                net = n
                live = true
                if (n == null) toast("Нейросеть не загрузилась, 3D будет проще. Проверьте свободное место")
                eyeBars()
            }
        }
    }

    private fun viewName() = when (proj) { Proj.FLAT -> "плоский"; Proj.P180 -> "180°"; Proj.P360 -> "360°"; Proj.FISH -> "рыбий глаз"; Proj.EAC -> "куб 360°" }

    /** Подписи и видимость всего, что зависит от режима. */
    private fun eyeBars() {
        fun show(id: Int, on: Boolean) { findViewById<View>(id).visibility = if (on) View.VISIBLE else View.GONE }
        show(R.id.gyro, pano && has)
        show(R.id.centerView, pano)
        show(R.id.profileBtn, glasses)
        show(R.id.liveBtn, layout == Layout.MONO)
        findViewById<TextView>(R.id.profileBtn).text = "Профиль $profile"
        findViewById<TextView>(R.id.viewBtn).text = "Вид: ${viewName()}"
        findViewById<View>(R.id.liveBtn).isSelected = live
        findViewById<View>(R.id.eyes).visibility = if (glasses) View.VISIBLE else View.GONE
        findViewById<SeekBar>(R.id.sizeBar).progress = Math.round(size - Glasses.SIZES.start)
        findViewById<SeekBar>(R.id.gapBar).progress = Math.round(gap - Glasses.GAPS.start)
        findViewById<TextView>(R.id.sizeText).text = "Размер ${Math.round(size)}%"
        findViewById<TextView>(R.id.gapText).text = "Расстояние ${Math.round(gap)} мм"
        findViewById<View>(R.id.optics).visibility = if (glasses) View.VISIBLE else View.GONE
        findViewById<View>(R.id.strengthBar).visibility = if (live) View.VISIBLE else View.GONE
        findViewById<View>(R.id.strengthText).visibility = if (live) View.VISIBLE else View.GONE
        findViewById<SeekBar>(R.id.opticsBar).progress = Math.round(optics)
        findViewById<SeekBar>(R.id.strengthBar).progress = strength
        findViewById<TextView>(R.id.opticsText).text = "Линзы ${Math.round(optics)}%"
        findViewById<TextView>(R.id.strengthText).text = "Сила 3D $strength%"
    }

    override fun onResume() {
        super.onResume()
        immersive()
        gl.onResume()
        shown = true
        session.isActive = true
        tellSession()
        setGyro(gyro)
        lastFrame = 0
        Choreographer.getInstance().postFrameCallback(this)
        if (ready && playing) player?.start()
    }

    override fun onPause() {
        getSystemService(SensorManager::class.java).unregisterListener(this)
        Choreographer.getInstance().removeFrameCallback(this)
        leftX = 0f; leftY = 0f; squeeze = false; rightX = 0f; rightY = 0f; hatX = 0f; hatY = 0f; zoom = 0f; scrub = -1f
        shown = false
        session.isActive = false
        keepProfile()
        if (ready) player?.let {
            it.pause()
            History.save(this, intent.data.toString(), intent.getStringExtra("name") ?: "Видео", it.currentPosition, seek.max)
        }
        gl.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(o: Bundle) {
        super.onSaveInstanceState(o)
        o.putBoolean("glasses", glasses)
        o.putString("proj", proj.name)
        o.putBoolean("live", live)
        o.putInt("at", if (ready) player?.currentPosition ?: 0 else resumeAt)
    }

    override fun onDestroy() {
        player?.release()
        player = null
        getSystemService(AudioManager::class.java).abandonAudioFocusRequest(focus)
        unregisterReceiver(unplugged)
        session.release()
        net?.close()
        super.onDestroy()
    }

    // ---------- видео ----------

    private val sound = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(sound)
        .setOnAudioFocusChangeListener { if (it < 0 && playing) toggle() }.build()

    /** Экран готов; повторный вызов — после потери контекста OpenGL. */
    private fun attach(s: Surface) {
        if (isDestroyed) return
        player?.let { it.setSurface(s); s.release(); return }
        val m = MediaPlayer()
        player = m
        try {
            m.setDataSource(this, intent.data!!)
            m.setSurface(s)
            m.setAudioAttributes(sound)
            m.setOnPreparedListener {
                ready = true
                seek.max = it.duration.coerceAtLeast(1)
                if (resumeAt > 0) seekTo(resumeAt)
                getSystemService(AudioManager::class.java).requestAudioFocus(focus)
                if (playing && shown) it.start()
                label()
            }
            m.setOnCompletionListener { playing = false; label(); if (vr) finish() else wake("КОНЕЦ") }
            m.setOnErrorListener { _, what, extra -> failed("$what/$extra"); true }
            m.prepareAsync()
        } catch (e: Exception) {
            Log.e("VRVideo", "player", e)
            failed(e.javaClass.simpleName)
        } finally {
            s.release()
        }
    }

    private fun failed(why: String) {
        toast("Телефон не смог проиграть это видео ($why)")
        finish()
    }

    private fun toggle() {
        if (!ready) return
        playing = !playing
        if (playing) {
            getSystemService(AudioManager::class.java).requestAudioFocus(focus)
            player?.start()
        } else player?.pause()
        label()
        wake(if (playing) "ИГРАЕТ" else "ПАУЗА")
    }

    private fun seekTo(ms: Int) {
        if (ready) player?.seekTo(ms.coerceIn(0, seek.max).toLong(), MediaPlayer.SEEK_CLOSEST)
        tellSession()
    }

    private fun skip(ms: Int) {
        if (!ready) return
        seekTo((player?.currentPosition ?: 0) + ms)
        wake((if (ms > 0) "+" else "−") + "${abs(ms) / 1000} СЕК")
    }

    // ---------- управление ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun touch(box: View) {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { zoomBy(1 / d.scaleFactor); return true }
        })
        var x = 0f
        var y = 0f
        var moved = false
        box.setOnTouchListener { v, e ->
            pinch.onTouchEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> moved = false
                MotionEvent.ACTION_POINTER_DOWN -> moved = true
                MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinch.isInProgress) {
                    val dx = e.x - x
                    val dy = e.y - y
                    // мелкое дрожание — это ещё касание, а не поворот
                    if (moved || hypot(dx, dy) > 12 * resources.displayMetrics.density) {
                        if (moved && pano) head.turn(-dx / v.width * fov, dy / v.width * fov)
                        moved = true
                    } else return@setOnTouchListener true
                }
                MotionEvent.ACTION_UP -> if (!moved) { if (bar.visibility == View.VISIBLE) hideBar() else touchBar() }
            }
            // после отпускания одного пальца из двух точка отсчёта — оставшийся
            val i = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.actionIndex == 0) 1 else 0
            x = e.getX(i); y = e.getY(i)
            true
        }
    }

    /** Масштаб: k меньше 1 — крупнее. В панораме меняется поле зрения, в очках — размер кадров. */
    private fun zoomBy(k: Float) {
        when {
            pano -> fov = (fov * k).coerceIn(35f, 125f)
            glasses -> { size = (size / k).coerceIn(Glasses.SIZES); eyeBars() }
            else -> near = (near / k).coerceIn(1f, 4f)
        }
    }

    private fun scale() = Math.round(if (pano) 9000 / fov else if (glasses) size else near * 100)

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (e.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK || e.action != MotionEvent.ACTION_MOVE) return super.onGenericMotionEvent(e)
        fun axis(vararg a: Int) = a.map { e.getAxisValue(it) }.maxBy { abs(it) }.let { if (abs(it) < DEAD) 0f else (it - DEAD * Math.signum(it)) / (1 - DEAD) }
        leftX = axis(MotionEvent.AXIS_X)
        leftY = axis(MotionEvent.AXIS_Y)
        rightX = axis(MotionEvent.AXIS_Z)
        rightY = axis(MotionEvent.AXIS_RZ)
        hatX = axis(MotionEvent.AXIS_HAT_X)
        hatY = axis(MotionEvent.AXIS_HAT_Y)
        zoom = axis(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE) - axis(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        val once = down && e.repeatCount == 0
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) arrow(-1, 0)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) arrow(1, 0)
            KeyEvent.KEYCODE_DPAD_UP -> if (down) arrow(0, 1)
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down) arrow(0, -1)
            // без меню работает только пауза: случайное касание ничего не меняет
            KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_SPACE -> if (once) toggle()
            // коротко — меню, долго — пауза: так хватит и пульта с одной кнопкой
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> when {
                once -> longPress = false
                down -> if (!longPress) { longPress = true; toggle() }
                !longPress -> { longPress = true; if (menuRow < 0) openMenu() else menu()[menuRow].let { if (it.act) it.change(1) else closeMenu() } }
            }
            KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_MENU -> if (once) { if (menuRow >= 0) closeMenu() else openMenu() }
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> return session.controller.dispatchMediaButtonEvent(e)
            KeyEvent.KEYCODE_BUTTON_L1 -> if (down && menuRow >= 0) skip(-10_000)
            KeyEvent.KEYCODE_BUTTON_R1 -> if (down && menuRow >= 0) skip(10_000)
            KeyEvent.KEYCODE_BUTTON_B -> if (once && menuRow >= 0) closeMenu()
            KeyEvent.KEYCODE_BUTTON_Y -> if (once && pano) { head.center(); wake("СМОТРИМ ПРЯМО") } // работает и без меню
            KeyEvent.KEYCODE_BUTTON_THUMBL -> squeeze = down
            KeyEvent.KEYCODE_BUTTON_THUMBR -> {} // чтобы Android не принял их за что-то своё
            else -> return super.dispatchKeyEvent(e)
        }
        return true
    }

    /** В меню — выбор строки и значения; в панораме без меню — осмотреться; иначе ничего. */
    private fun arrow(x: Int, y: Int) {
        if (menuRow >= 0) {
            val m = menu()
            if (y != 0) menuRow = (menuRow - y + m.size) % m.size else if (m[menuRow].value.isNotEmpty()) m[menuRow].change(x)
            menuRow = menuRow.coerceAtMost(menu().size - 1) // со сменой вида строк бывает меньше
            wake()
        } else if (pano) head.turn(x * 6f, y * 6f)
    }

    private fun setGyro(on: Boolean) {
        gyro = on
        findViewById<View>(R.id.gyro).isSelected = on
        val s = getSystemService(SensorManager::class.java)
        s.unregisterListener(this)
        head.phone(null)
        if (on) s.registerListener(this, s.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR), 10_000)
        if (pano) {
            // с гироскопом экран не должен переворачиваться, когда смотрят вверх или вниз
            requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            if (has) prefs.edit().putBoolean("gyro", on).apply()
        }
    }

    private val raw = FloatArray(9)
    private val turned = FloatArray(9)

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(raw, e.values)
        @Suppress("DEPRECATION")
        val screen = windowManager.defaultDisplay.rotation
        val (x, y) = when (screen) {
            Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
            Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
            Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
            else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
        }
        SensorManager.remapCoordinateSystem(raw, x, y, turned)
        head.phone(turned.copyOf())
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /** Каждый кадр: стики поворачивают вид плавно, панель обновляется и прячется. */
    override fun doFrame(now: Long) {
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.1f)
        lastFrame = now
        val x = if (abs(hatX) > abs(rightX)) hatX else rightX
        val y = if (abs(hatY) > abs(rightY)) hatY else rightY
        if (menuRow >= 0) {
            val ms = now / 1_000_000
            if (steps.step(maxOf(abs(x), abs(y)), ms)) {
                if (abs(x) > abs(y)) arrow(if (x > 0) 1 else -1, 0) else arrow(0, if (y < 0) 1 else -1)
            }
            if (zoom != 0f) { zoomBy(1 + zoom * dt); wake() }
        } else if (pano && (x != 0f || y != 0f)) {
            // чем ближе вид, тем медленнее поворот; у края стика быстрее
            val v = fov * 1.2f * dt
            head.turn(x * abs(x) * v, -y * abs(y) * v)
        }
        if (squeeze) { // вправо и вверх — крупнее, влево и вниз — мельче
            val a = if (abs(leftX) > abs(leftY)) leftX else -leftY
            if (a != 0f) { zoomBy(1 - a * abs(a) * dt); wake("МАСШТАБ ${scale()}%") }
            scrubReady = false // отпустили кнопку, а стик ещё отклонён: не мотать
        } else if (leftX == 0f) scrubReady = true
        scrub(dt, now / 1_000_000)
        if (ready && subs != null) player?.let { clockUs = it.currentPosition * 1000L }
        if (bar.visibility == View.VISIBLE) {
            if (ready && !dragging) player?.currentPosition?.let { seek.progress = it; clock(it) }
            if (!dragging && now / 1_000_000 > hideAt) hideBar()
        }
        showHud(now / 1_000_000)
        Choreographer.getInstance().postFrameCallback(this)
    }

    /** Левый стик мотает видео: время видно сразу, картинка догоняет. */
    private fun scrub(dt: Float, now: Long) {
        // начать можно только уверенным движением вбок, лёгкое касание не считается
        if (scrubReady && ready && leftX != 0f && (scrub >= 0 || abs(leftX) > 0.35f && abs(leftX) > abs(leftY))) {
            if (scrub < 0) { scrub = (player?.currentPosition ?: 0).toFloat(); wake() }
            scrub = (scrub + Scrub.step(leftX, seek.max, dt)).coerceIn(0f, maxOf(0f, seek.max - 1000f))
            hudUntil = now + if (menuRow >= 0) 15_000 else 2_000
            if (now - scrubAt > 300) { scrubAt = now; player?.seekTo(scrub.toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC) }
        } else if (scrub >= 0) {
            seekTo(scrub.toInt())
            scrub = -1f
        }
    }

    // ---------- панель ----------

    private fun touchBar() {
        hideAt = System.nanoTime() / 1_000_000 + 4_000
        bar.visibility = View.VISIBLE
    }

    private fun hideBar() { bar.visibility = View.GONE }

    /** Нажали кнопку: загораются приборы. Сами гаснут. */
    private fun wake(text: String = "") {
        if (bar.visibility == View.VISIBLE) { touchBar(); return }
        val now = System.nanoTime() / 1_000_000
        if (now > hudUntil) power = Telemetry.read(this)
        hudUntil = now + if (menuRow >= 0) 15_000 else 3_000
        if (text.isNotEmpty()) { hudText = text; hudTextUntil = now + 1_500 }
        hudAt = 0
    }

    private fun showHud(now: Long) {
        if (now > hudUntil || bar.visibility == View.VISIBLE) { hud = null; menuRow = -1; return }
        if (now - hudAt < 100) return
        hudAt = now
        val m = head.matrix()
        val at = if (scrub >= 0) scrub.toInt() else if (ready) player?.currentPosition ?: 0 else 0
        hud = HudState(
            Telemetry.time(), power.battery, power.heat, at, seek.max,
            intent.getStringExtra("name") ?: "", if (pano) Math.toDegrees(kotlin.math.atan2(m[2], m[8]).toDouble()).toFloat() else null,
            if (scrub >= 0) stamp(at / 1000) else if (now < hudTextUntil) hudText else "",
            // пока мотаем, меню не закрывает картинку
            if (menuRow >= 0 && scrub < 0) menu().map { it.name to it.value } else null, menuRow
        )
    }

    private val sounds by lazy { getSystemService(AudioManager::class.java) }

    /** act — строка-действие: срабатывает от A. В остальных A закрывает меню, а значение меняют влево и вправо. */
    private class Row(val name: String, val value: String, val act: Boolean = false, val change: (Int) -> Unit)

    private fun menu(): List<Row> {
        val eyes = glasses
        return listOfNotNull(
            if (eyes) Row("Профиль", "$profile из ${Profiles.COUNT}") { setProfile(it) } else null,
            Row("Вид", viewName()) { setView(it) },
            if (layout == Layout.MONO) Row("3D на лету", if (loading) "включаю" else if (live && eyes) "вкл" else "выкл", true) { setLive(!(live && eyes)) } else null,
            if (eyes && live) Row("Сила 3D", "$strength%") { strength = (strength + it * 5).coerceIn(0, 100); tuned() } else null,
            if (eyes) Row("Размер", "${Math.round(size)}%") { size = (size + it * 2).coerceIn(Glasses.SIZES); tuned() } else null,
            if (eyes) Row("Расстояние", "${Math.round(gap)} мм") { gap = (gap + it).coerceIn(Glasses.GAPS); tuned() } else null,
            if (eyes) Row("Линзы", "${Math.round(optics)}%") { optics = (optics + it * 5).coerceIn(0f, 100f); tuned() } else null,
            // в очках у плоского видео масштаб — это «Размер»
            if (pano || !eyes) Row("Масштаб", "${scale()}%") { zoomBy(if (it > 0) 0.95f else 1 / 0.95f); wake() } else null,
            if (subs != null) Row("Субтитры", if (subsOn) "вкл" else "выкл", true) { subsOn = !subsOn; findViewById<View>(R.id.subsBtn).isSelected = subsOn; wake() } else null,
            if (pano) Row("Смотреть прямо", "", true) { closeMenu(); head.center() } else null,
            Row("Для очков", if (eyes) "вкл" else "выкл", true) { setGlasses(!glasses) },
            Row("Громкость", "${sounds.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / sounds.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}%") {
                sounds.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (it > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, 0); wake()
            },
            if (eyes || vr) Row("Другое видео", "", true) { if (!vr) startActivity(Intent(this, LibraryActivity::class.java)); finish() } else null,
            if (!vr) Row("Закрыть видео", "", true) { finish() } else null
        )
    }

    private fun tuned() { eyeBars(); wake() }

    private fun openMenu() {
        hideBar()
        menuRow = 0
        steps.reset()
        hudTextUntil = 0
        wake()
    }

    private fun closeMenu() { menuRow = -1; hudUntil = 0 }

    private fun keys() = AlertDialog.Builder(this).setTitle("Управление").setMessage(
        "Экран\nКоснуться: показать или убрать панель" + (if (pano) "\nВести пальцем: осмотреться" else "") + "\nДва пальца: масштаб" +
            "\n\nДжойстик\nX или Start: пауза, работает всегда\nA: открыть меню с настройками" +
            (if (pano) "\nПравый стик: осмотреться\nY: смотреть прямо" else "") +
            "\nЛевый стик: перемотка\nЛевый стик с зажатой кнопкой: масштаб, вправо и вверх крупнее, влево и вниз мельче\n\nВ меню\nПравый стик или крестовина: выбрать строку и изменить значение\nL1 и R1: на 10 секунд назад и вперёд" +
            "\nКурки: масштаб" +
            "\nA или B: закрыть меню\n\nПрофили\nВсё, что вы настроили, само запоминается в выбранном профиле\n\nГарнитура\nКнопка: пауза"
    ).setPositiveButton("Понятно", null).show()

    private fun label() {
        findViewById<TextView>(R.id.play).text = if (playing) "Пауза" else "Играть"
        tellSession()
    }

    /** Без этого Android не знает, что здесь плеер, и кнопки гарнитуры уходят другому приложению. */
    private fun tellSession() = session.setPlaybackState(
        PlaybackState.Builder().setActions(
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_SEEK_TO
        ).setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, if (ready) (player?.currentPosition ?: 0).toLong() else 0L, 1f).build()
    )

    private fun clock(ms: Int) {
        findViewById<TextView>(R.id.clock).text = stamp(ms / 1000) + " / " + stamp(seek.max / 1000)
    }

    private fun stamp(s: Int) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    // ---------- рисование ----------

    private inner class Screen(private val w: Int, private val h: Int) : GLSurfaceView.Renderer {
        private lateinit var r: Renderer
        private lateinit var tex: Tex
        private lateinit var st: SurfaceTexture
        private val m = FloatArray(16)
        private val dpmm = resources.displayMetrics.xdpi / 25.4f
        private val flat = shape().let { (a, b) -> a.toFloat() / b }
        private var made: Live? = null
        private var caption: Caption? = null
        private var panel: HudLayer? = null
        private var page: Target? = null
        private var shownAt = 0L
        private var wasPano = false
        private var vw = 1
        private var vh = 1

        override fun onSurfaceCreated(g: GL10?, c: EGLConfig?) {
            r = Renderer(assets, w, h, net)
            made = null; caption = null; panel = null; page = null // прежние текстуры пропали вместе с контекстом
            shownAt = 0
            tex = oesTex()
            st = SurfaceTexture(tex.id)
            val s = Surface(st)
            runOnUiThread { attach(s) }
        }

        override fun onSurfaceChanged(g: GL10?, w: Int, h: Int) {
            vw = w; vh = h
            page?.let { GLES30.glDeleteFramebuffers(1, intArrayOf(it.fbo), 0); GLES30.glDeleteTextures(1, intArrayOf(it.tex.id), 0) }
            page = null
        }

        override fun onDrawFrame(g: GL10?) {
            st.updateTexImage()
            st.getTransformMatrix(m)
            if (st.timestamp == 0L) { // первого кадра ещё нет
                GLES30.glClearColor(0f, 0f, 0f, 1f)
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                return
            }
            // поворот из файла плеер уже учёл в матрице текстуры, поэтому здесь 0
            val turn = head.matrix()
            val p = proj // вид могут сменить посреди кадра
            val pano = p != Proj.FLAT
            val lens = lens(p)
            val look = Look(0f, 0f, fov, lens)
            val h = hud
            val text = if (subsOn) subs?.at(clockUs) ?: "" else ""
            if (!glasses) {
                if (pano) r.panoDirect(tex, m, 0, layout, p, look, vw, vh, turn)
                else {
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                    GLES30.glClearColor(0f, 0f, 0f, 1f)
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
                    val f = Glasses.fit(vw, vh, flat, near)
                    r.direct(tex, m, 0, Renderer.crop(layout), f.w, f.h, lens, x = f.x, y = f.y)
                }
                val b = Glasses.Box(0, 0, vw, vh)
                say(text, listOf(b), 0)
                if (h != null) show(h, b, 0, 0)
                return
            }
            val l = if (live) made ?: Live(r, net).also { made = it } else null
            if (l != null) {
                l.poll()
                val new = st.timestamp != shownAt || pano != wasPano
                if (new || l.stale(strength)) { if (pano) l.pano(tex, m, strength, new) else l.frame(tex, m, strength, new) }
                shownAt = st.timestamp
                wasPano = pano
            }
            val boxes = Glasses.place(vw, vh, dpmm, if (pano) 0f else flat, gap, size)
            val to = if (optics > 0) page ?: newTarget(vw, vh).also { page = it } else null
            val fbo = to?.fbo ?: 0
            val deep = if (pano) l?.deep else null
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST) // кадр одного глаза не залезает на половину другого
            boxes.forEachIndexed { e, b ->
                GLES30.glScissor(e * vw / 2, 0, vw / 2, vh)
                if (deep != null) r.panoLive(tex, m, deep, strength, p, look, b, turn, fbo, e == 1)
                else if (l != null && !pano) r.show(l.out.tex, Renderer.crop(Layout.SBS, e == 1), b, fbo)
                else if (pano) r.panoDirect(tex, m, 0, layout, p, look, b.w, b.h, turn, fbo = fbo, x = b.x, y = b.y, right = e == 1)
                else r.direct(tex, m, 0, Renderer.crop(layout, e == 1), b.w, b.h, lens, fbo = fbo, x = b.x, y = b.y)
                val seen = Glasses.seen(b, e * vw / 2, (e + 1) * vw / 2, vh)
                say(text, listOf(seen), fbo)
                if (h != null) show(h, seen, (if (e == 0) 1 else -1) * b.w / 125, fbo)
            }
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            if (to != null) r.lens(to.tex, minOf(gap * dpmm, vw * 0.75f), optics / 100 * 0.5f)
        }

        private fun show(h: HudState, b: Glasses.Box, shift: Int, fbo: Int) =
            (panel ?: HudLayer(assets).also { panel = it }).draw(h, b, shift, fbo, 60) { c, w, h1 -> HudArt.glasses(c, w, h1, h) }

        private fun say(text: String, boxes: List<Glasses.Box>, fbo: Int) {
            if (text.isEmpty()) return
            val c = caption ?: Caption(assets).also { caption = it }
            c.draw(text, boxes[0].w, boxes[0].h, boxes, fbo)
        }
    }
}
