package com.vrvideo.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("ui", MODE_PRIVATE) }
    private lateinit var preview: Preview
    private var uri: Uri? = null
    private var info: VideoInfo? = null
    private var found: Detected? = null
    private var before: Bitmap? = null
    private var after: Bitmap? = null

    private var toVr = true
    private var ai = true
    private var enhance = false
    private var full = false
    private var layout = Layout.SBS
    private var srcHalf = true
    private var proj = Proj.FLAT
    private var yaw = 0f
    private var pitch = 0f
    private var showAfter = true
    private var canFull = true
    private var cutFrom = 0L // кусок для конвертации, мкс; cutTo = 0 — до конца
    private var cutTo = 0L
    private val subsFile by lazy { File(filesDir, "subs.srt") }
    private var subsName = ""
    private var more = false // раскрыты ли тонкие настройки

    private fun <T : View> v(id: Int): T = findViewById(id)
    private fun show(id: Int, on: Boolean) { v<View>(id).visibility = if (on) View.VISIBLE else View.GONE }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.main)
        dress(findViewById<View>(android.R.id.content))
        preview = Preview(applicationContext)
        Update.schedule(this)
        ai = prefs.getBoolean("ai", true)
        full = prefs.getBoolean("full", false)
        enhance = prefs.getBoolean("enhance", false)
        v<SeekBar>(R.id.strength).progress = prefs.getInt("strength", 50)

        v<View>(R.id.pick).setOnClickListener { pick() }
        v<View>(R.id.library).setOnClickListener { preview.sleep(); startActivity(Intent(this, LibraryActivity::class.java)) }
        click(R.id.toVr) { toVr = true }
        click(R.id.to2d) { if (toVr || straight()) { toVr = false; sourceType() } }
        click(R.id.straighten) {
            toVr = false; proj = Proj.FLAT; layout = Layout.MONO; srcHalf = false; showAfter = true
            resetLens(); guessLens()
        }
        v<SeekBar>(R.id.lens).setOnSeekBarChangeListener(onSeek { })
        v<View>(R.id.lensAuto).setOnClickListener { guessLens() }
        click(R.id.before) { showAfter = false }
        click(R.id.after) { showAfter = true }
        click(R.id.fast) { ai = false }
        click(R.id.ai) { ai = true }
        click(R.id.asIs) { enhance = false }
        click(R.id.enhance) { enhance = true }
        click(R.id.half) { full = false }
        click(R.id.full) { if (canFull) full = true else toast("Телефон не умеет кодировать такой широкий кадр") }
        click(R.id.sbs) { layout = Layout.SBS; guessHalf() }
        click(R.id.ou) { layout = Layout.OU; guessHalf() }
        click(R.id.mono) { layout = Layout.MONO }
        click(R.id.flat) { setProj(Proj.FLAT) }
        click(R.id.p180) { setProj(Proj.P180) }
        click(R.id.p360) { setProj(Proj.P360) }
        click(R.id.fish) { setProj(Proj.FISH) }
        click(R.id.eac) { setProj(Proj.EAC) }
        click(R.id.center) { yaw = 0f; pitch = 0f; showAfter = true }
        v<View>(R.id.image).setOnTouchListener(lookAround())
        v<SeekBar>(R.id.fov).setOnSeekBarChangeListener(onSeek { })
        click(R.id.srcHalf) { srcHalf = true }
        click(R.id.srcFull) { srcHalf = false }
        v<SeekBar>(R.id.strength).setOnSeekBarChangeListener(onSeek { prefs.edit().putInt("strength", it).apply() })
        v<SeekBar>(R.id.position).setOnSeekBarChangeListener(onSeek { })
        v<View>(R.id.watch).setOnClickListener { info?.let { i -> uri?.let { u -> preview.sleep(); PlayerActivity.open(this, u, i, params(), if (subsName.isEmpty()) null else subsFile.path) } } }
        v<View>(R.id.subs).setOnClickListener { chooseSubs() }
        v<View>(R.id.more).setOnClickListener { more = !more; refresh() }
        v<View>(R.id.cutStart).setOnClickListener { cutFrom = position(); if (cutTo in 1..cutFrom) cutTo = 0; refresh() }
        v<View>(R.id.cutEnd).setOnClickListener { cutTo = position(); if (cutFrom >= cutTo) cutFrom = 0; refresh() }
        v<View>(R.id.cutNone).setOnClickListener { cutFrom = 0; cutTo = 0; refresh() }
        v<View>(R.id.addQueue).setOnClickListener { enqueue() }
        v<View>(R.id.runQueue).setOnClickListener { if (Job.load(this, false) == null && Job.next(this) != null) launch(false) }
        v<View>(R.id.chargeOnly).setOnClickListener {
            Care.setChargeOnly(this, !Care.chargeOnly(this))
            if (Care.chargeOnly(this)) toast("Запустите очередь и поставьте телефон на зарядку: начну, когда она пойдёт")
            refresh()
        }
        v<View>(R.id.clearQueue).setOnClickListener { Job.queue(this).forEach { it.remove(this, true) }; refresh() }
        v<View>(R.id.updateCheck).setOnClickListener { Update.check(this, true) }
        v<View>(R.id.updateGo).setOnClickListener {
            // установка закрывает приложение, конвертация бы оборвалась
            if (Status.running) toast("Сначала дождитесь конца конвертации или нажмите «Пауза»") else Update.install(this)
        }
        v<View>(R.id.sample).setOnClickListener { start(true) }
        v<View>(R.id.convert).setOnClickListener { start(false) }
        v<View>(R.id.pause).setOnClickListener {
            if (Status.running) { it.isEnabled = false; ConvertService.pause(this) } else resumeJob()
        }
        v<View>(R.id.cancel).setOnClickListener { cancel() }
        v<View>(R.id.openResult).setOnClickListener {
            Status.result?.let { u -> preview.sleep(); PlayerActivity.openResult(this, u, Status.width, Status.height, Status.sbs, Status.half, Status.name) }
        }
        v<View>(R.id.otherPlayer).setOnClickListener { send(Intent.ACTION_VIEW) }
        v<View>(R.id.shareResult).setOnClickListener { send(Intent.ACTION_SEND) }

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        if (b == null && intent.action == Intent.ACTION_VIEW && intent.data != null) sent(intent)
        else (b?.getString("uri") ?: prefs.getString("uri", null))?.let { u ->
            // после поворота экрана или возврата открываем то же видео, если доступ сохранился
            if (Source.net(Uri.parse(u)) || contentResolver.persistedUriPermissions.any { it.uri.toString() == u }) open(Uri.parse(u))
        }
        refresh()
    }

    override fun onStart() {
        super.onStart()
        Status.listener = { status() }
        Update.listener = { updates() }
        updates()
        Update.check(this, false)
        show(R.id.wait, false) // просмотр мог прервать подготовку кадра
        if (!Status.running) Job.load(this, false)?.keepDraft(this)
        status()
        refresh() // список недавних мог измениться после просмотра
    }

    override fun onStop() {
        Status.listener = null
        Update.listener = null
        super.onStop()
    }

    override fun onDestroy() {
        preview.quit()
        super.onDestroy()
    }

    private fun click(id: Int, f: () -> Unit) = v<View>(id).setOnClickListener {
        f()
        prefs.edit().putBoolean("ai", ai).putBoolean("full", full).putBoolean("enhance", enhance).apply()
        refresh()
        if (id == R.id.before || id == R.id.after) picture() else render()
    }

    private fun onSeek(save: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
            if (!user) return
            save(p)
            if (s.id == R.id.strength || s.id == R.id.fov || s.id == R.id.lens) { showAfter = true; render() }
            refresh()
        }
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) { if (s.id == R.id.position) render() }
    }

    // ---------- выбор видео ----------

    private fun pick() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "application/x-matroska", "application/octet-stream"))
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 1)
        } catch (_: Exception) { toast("На телефоне нет выбора файлов") }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val u = data?.data ?: return
        if (result != RESULT_OK) return
        if (code == 3) return loadSubs(u.lastPathSegment?.substringAfterLast('/') ?: "файл") {
            Subs.parse(contentResolver.openInputStream(u)!!.use { it.readBytes() })
        }
        if (code != 1) return
        runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        Status.result = null
        Status.note = ""
        open(u)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (i.action == Intent.ACTION_VIEW && i.data != null) sent(i)
    }

    /** Видео прислали из Kino или через «Открыть с помощью». watch — сразу показать в 3D, без настройки. */
    private fun sent(i: Intent) {
        val u = i.data!!
        runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        if (Source.net(u)) Source.remember(this, u, i.getStringExtra("name").orEmpty(), i.getStringExtra("referer").orEmpty(), i.getStringExtra("ua").orEmpty())
        if (Status.running) { toast("Идёт конвертация. Когда закончится, откройте видео ещё раз"); return }
        Status.result = null
        Status.note = ""
        watchNow = i.getBooleanExtra("watch", false)
        open(u)
    }

    private var watchNow = false

    private fun open(u: Uri) {
        uri = u
        info = null; before = null; after = null; found = null
        cutFrom = 0; cutTo = 0; subsName = ""
        v<TextView>(R.id.fileInfo).text = "Открываю…"
        picture()
        refresh()
        preview.open(u) { i, d, err ->
            if (u != uri || isDestroyed) return@open
            if (i == null) {
                uri = null
                refresh()
                v<TextView>(R.id.fileInfo).text = err
                return@open
            }
            prefs.edit().putString("uri", u.toString()).apply()
            info = i
            found = d
            toVr = d == null // уже 3D — значит, скорее всего, нужно обратно
            sourceType()
            canFull = EncoderPick.find(i.w * 2, i.h) != null
            if (!canFull) full = false
            v<SeekBar>(R.id.position).progress = 300
            refresh()
            if (watchNow) { watchNow = false; v<View>(R.id.watch).performClick() }
            render()
        }
    }

    /** Вернуть тип видео, который определился при открытии. */
    private fun sourceType() {
        val d = found
        proj = d?.proj ?: Proj.FLAT
        yaw = 0f; pitch = 0f
        if (d != null) { layout = d.layout; srcHalf = d.half } else { layout = Layout.SBS; guessHalf() }
        resetLens()
    }

    /** Обычный кадр с выгнутыми линиями: ни 3D, ни панорама. */
    private fun straight() = !toVr && proj == Proj.FLAT && layout == Layout.MONO

    /** Градусы объектива по ползунку: у «рыбьего глаза» 150–230°, у плоского кадра 0–60°. */
    private fun lens(): Float {
        val p = v<SeekBar>(R.id.lens).progress
        return if (proj == Proj.FISH) 150 + p * 0.8f else p * 0.6f
    }

    private fun resetLens() { v<SeekBar>(R.id.lens).progress = if (proj == Proj.FISH) 50 else 0 }

    private fun guessLens() {
        if (info == null) return
        val u = uri
        val p = proj
        val l = layout
        v<View>(R.id.lensAuto).isEnabled = false
        preview.guessLens(params()) { a ->
            if (isDestroyed) return@guessLens
            v<View>(R.id.lensAuto).isEnabled = true
            if (u != uri || toVr || p != proj || l != layout) return@guessLens // пока считали, выбрали другое
            if (a == null) { toast("В кадре мало прямых линий. Подвиньте ползунок сами"); return@guessLens }
            if (a == 0f) toast("Видео и так ровное")
            v<SeekBar>(R.id.lens).progress = Math.round(if (p == Proj.FISH) (a - 150) / 0.8f else a / 0.6f)
            showAfter = true
            refresh()
            render()
        }
    }

    // ---------- субтитры ----------

    private fun chooseSubs() {
        val u = uri ?: return
        thread {
            val tracks = SubsFile.tracks(this, u)
            runOnUiThread {
                if (isDestroyed || u != uri) return@runOnUiThread
                val items = listOf("Выбрать файл (SRT, ASS, VTT)") + tracks.map { it.second } + if (subsName.isEmpty()) emptyList() else listOf("Без субтитров")
                AlertDialog.Builder(this).setTitle("Субтитры").setItems(items.toTypedArray()) { _, n ->
                    when {
                        n == 0 -> runCatching {
                            @Suppress("DEPRECATION")
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 3)
                        }
                        n <= tracks.size -> {
                            toast("Читаю субтитры из видео, для фильма это может занять минуту")
                            loadSubs(tracks[n - 1].second) { SubsFile.read(this, u, tracks[n - 1].first) }
                        }
                        else -> { subsName = ""; refresh() }
                    }
                }.show()
            }
        }
    }

    private fun loadSubs(name: String, read: () -> Subs) {
        val u = uri
        thread {
            val s = runCatching(read).getOrNull()
            if (s != null && s.cues.isNotEmpty()) subsFile.writeText(s.toSrt())
            runOnUiThread {
                if (isDestroyed || u != uri) return@runOnUiThread
                if (s == null || s.cues.isEmpty()) toast("Не нашёл субтитров в этом файле") else subsName = "$name, ${s.cues.size} реплик"
                refresh()
            }
        }
    }

    // ---------- обновление ----------

    private fun updates() {
        val f = Update.found
        show(R.id.updateBox, f != null)
        if (f != null) {
            v<TextView>(R.id.updateTitle).text = "Есть новая версия ${f.name}"
            v<TextView>(R.id.updateNotes).text = Update.text.ifEmpty { f.notes }
        }
        v<Button>(R.id.updateGo).isEnabled = !Update.busy
        v<Button>(R.id.updateGo).text = if (Update.file == null) "Обновить" else "Установить"
        v<TextView>(R.id.version).text = "Версия ${Update.mine(this).versionName}" + if (f == null && Update.text.isNotEmpty()) " · ${Update.text}" else ""
    }

    // ---------- недавние ----------

    private fun recent() {
        val box = v<LinearLayout>(R.id.recent)
        box.removeAllViews()
        val all = History.list(this).filter { it.uri != uri?.toString() }
        show(R.id.recentLabel, all.isNotEmpty() && !Status.running)
        show(R.id.recent, all.isNotEmpty() && !Status.running)
        for (h in all) box.addView(TextView(this, null, 0, R.style.Item).apply {
            text = h.name + "\n" + if (h.at > 0) "Остановились на ${clock(h.at / 1000L)} из ${clock(h.length / 1000L)}" else "Просмотрено"
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            background = HudBack(resources.displayMetrics.density, "btn")
            setPadding((16 * resources.displayMetrics.density).toInt(), paddingTop, paddingRight, paddingBottom)
            setOnClickListener { Status.result = null; Status.note = ""; open(Uri.parse(h.uri)); status() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * resources.displayMetrics.density).toInt() })
    }

    private fun setProj(p: Proj) {
        if (p == proj) return
        proj = p
        yaw = 0f; pitch = 0f
        showAfter = true
        val i = info ?: return
        if (p == Proj.FLAT) { layout = if (i.w < i.h * 1.2f) Layout.OU else Layout.SBS; guessHalf() }
        else layout = Pano.layoutByShape(p, i.w, i.h)
        resetLens()
    }

    private fun look() = Look(yaw, pitch, 60f + v<SeekBar>(R.id.fov).progress, lens())

    /** Панораму поворачивают пальцем прямо на кадре «Стало». */
    @SuppressLint("ClickableViewAccessibility")
    private fun lookAround() = object : View.OnTouchListener {
        private var x = 0f
        private var y = 0f
        override fun onTouch(view: View, e: MotionEvent): Boolean {
            if (toVr || proj == Proj.FLAT || !showAfter || after == null) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.parent.requestDisallowInterceptTouchEvent(true) // иначе прокрутится экран
                MotionEvent.ACTION_MOVE -> {
                    val l = look()
                    yaw -= (e.x - x) / view.width * l.fov
                    pitch = (pitch + (e.y - y) / view.height * l.vertical(16f / 9)).coerceIn(-85f, 85f)
                    if (proj.span != 360) yaw = yaw.coerceIn(-85f, 85f)
                    else if (yaw > 180) yaw -= 360 else if (yaw < -180) yaw += 360
                    render(quiet = true)
                }
            }
            x = e.x; y = e.y
            return true
        }
    }

    private fun guessHalf() { info?.let { srcHalf = Detect.halfByShape(layout, it.w, it.h) } }

    override fun onSaveInstanceState(o: Bundle) {
        super.onSaveInstanceState(o)
        uri?.let { o.putString("uri", it.toString()) }
    }

    // ---------- просмотр ----------

    private fun position() = (info?.durUs ?: 0) / 1000 * v<SeekBar>(R.id.position).progress

    private fun render(quiet: Boolean = false) {
        if (info == null || Status.running) return
        val u = uri
        if (!quiet) show(R.id.wait, true)
        preview.render(position(), params()) { b, a, err ->
            if (u != uri || isDestroyed) return@render
            show(R.id.wait, false)
            before = b
            after = a
            if (err.isNotEmpty()) toast(err)
            picture()
        }
    }

    private fun params() = Preview.Params(toVr, ai, full, v<SeekBar>(R.id.strength).progress, layout, srcHalf, proj, look())

    private fun picture() = v<ImageView>(R.id.image).setImageBitmap(if (showAfter) after ?: before else before)

    @SuppressLint("SetTextI18n")
    private fun refresh() {
        val i = info
        show(R.id.settings, i != null && !Status.running)
        v<Button>(R.id.pick).text = if (i == null) "Выбрать видео" else "Другое видео"
        if (i != null) {
            v<TextView>(R.id.fileInfo).text = "${i.name}\n${i.w}×${i.h} · ${"%.0f".format(i.fps)} к/с · ${time(i.durUs / 1_000_000)}" +
                (if (i.size > 0) " · " + size(i.size) else "") + (if (i.hdr) " · HDR" else "") +
                (found?.let { "\nПохоже на " + (if (it.proj == Proj.FLAT) "3D: ${it.layout} ${if (it.half) "Half" else "Full"}"
                    else (if (it.proj == Proj.FISH) "панораму «рыбий глаз»" else if (it.proj == Proj.EAC) "панораму 360° на гранях куба" else "панораму ${it.proj.span}°") + (if (it.layout == Layout.MONO) "" else ", 3D ${it.layout}")) } ?: "")
        } else if (uri == null) v<TextView>(R.id.fileInfo).text = "Обычное видео станет 3D для VR-очков, а 3D — снова обычным"
        fun sel(id: Int, on: Boolean) { v<View>(id).isSelected = on }
        sel(R.id.toVr, toVr); sel(R.id.to2d, !toVr && !straight()); sel(R.id.straighten, straight())
        sel(R.id.before, !showAfter); sel(R.id.after, showAfter)
        sel(R.id.fast, !ai); sel(R.id.ai, ai)
        sel(R.id.asIs, !enhance); sel(R.id.enhance, enhance)
        sel(R.id.half, !full); sel(R.id.full, full)
        sel(R.id.sbs, layout == Layout.SBS); sel(R.id.ou, layout == Layout.OU); sel(R.id.mono, layout == Layout.MONO)
        sel(R.id.flat, proj == Proj.FLAT); sel(R.id.p180, proj == Proj.P180); sel(R.id.p360, proj == Proj.P360); sel(R.id.fish, proj == Proj.FISH); sel(R.id.eac, proj == Proj.EAC)
        val pano = proj != Proj.FLAT
        show(R.id.mono, pano)
        show(R.id.panoBox, pano)
        show(R.id.halfBox, !pano)
        v<TextView>(R.id.fovLabel).text = "Угол обзора · ${look().fov.toInt()}°"
        sel(R.id.srcHalf, srcHalf); sel(R.id.srcFull, !srcHalf)
        v<View>(R.id.full).alpha = if (canFull) 1f else 0.4f
        show(R.id.vrBox, toVr)
        show(R.id.sizeBox, toVr)
        show(R.id.moreBox, more)
        // что изменено, видно и в свёрнутом виде
        val changed = listOfNotNull("кусок".takeIf { cutFrom != 0L || cutTo != 0L }, "Full".takeIf { toVr && full }, "субтитры".takeIf { subsName.isNotEmpty() })
        v<Button>(R.id.more).text = (if (more) "Свернуть настройки" else "Тонкие настройки") + if (changed.isEmpty()) "" else " · " + changed.joinToString(", ")
        show(R.id.flatBox, !toVr && !straight())
        show(R.id.lensBox, !toVr && (proj == Proj.FLAT || proj == Proj.FISH))
        v<TextView>(R.id.lensLabel).text =
            if (proj == Proj.FISH) "Угол объектива · ${Math.round(lens())}°" else "Выпрямление · ${v<SeekBar>(R.id.lens).progress}%"
        show(R.id.notVr, !toVr && !straight() && i != null && found == null)
        v<TextView>(R.id.depthHint).text =
            if (ai) "Нейросеть видит, что ближе, а что дальше. Медленно, телефон греется"
            else "Глубина условная, одинаковая для любых сцен. Быстро, подходит для фильмов"
        v<TextView>(R.id.strengthLabel).text = "Сила 3D · ${v<SeekBar>(R.id.strength).progress}%"
        v<TextView>(R.id.sizeHint).text =
            if (full) "Каждому глазу полный кадр: чётче, но файл больше" else "Каждому глазу половина ширины: понимают почти все плееры"
        v<TextView>(R.id.cutLabel).text = if (cutFrom == 0L && cutTo == 0L) "Конвертировать · всё видео"
            else "Конвертировать · с ${clock(cutFrom / 1_000_000)} до ${if (cutTo == 0L) "конца" else clock(cutTo / 1_000_000)}"
        show(R.id.cutNone, cutFrom != 0L || cutTo != 0L)
        v<Button>(R.id.subs).text = if (subsName.isEmpty()) "Субтитры: нет" else "Субтитры: $subsName"
        v<Button>(R.id.watch).text = if (toVr) "Смотреть в 3D сейчас" else "Смотреть сейчас"
        val queue = if (Status.running) emptyList() else Job.queue(this)
        show(R.id.queueBox, queue.isNotEmpty())
        v<TextView>(R.id.queueText).text = queue.withIndex().joinToString("\n") { (n, j) -> "${n + 1}. ${j.name}" }
        show(R.id.runQueue, Job.load(this, false) == null)
        v<Button>(R.id.chargeOnly).text = "Работать только на зарядке: " + if (Care.chargeOnly(this)) "да" else "нет"
        recent()
        head()
        v<TextView>(R.id.positionLabel).text = "Кадр · " + clock(position() / 1_000_000)
    }

    // ---------- запуск ----------

    /** Предупредить, если из обычного видео пытаются достать кадр одного глаза. @return true — ждём ответа */
    private fun notVr(anyway: () -> Unit): Boolean {
        if (toVr || straight() || found != null) return false
        AlertDialog.Builder(this).setTitle("Похоже, это обычное видео")
            .setMessage("В нём не видно двух кадров для левого и правого глаза. Если продолжить, от картинки останется половина, растянутая на весь экран.\n\nЧтобы вернуть обычное видео из VR, выберите VR-файл: в его названии есть «3D».")
            .setPositiveButton("Выбрать VR-файл") { _, _ -> pick() }
            .setNeutralButton("Всё равно") { _, _ -> anyway() }
            .setNegativeButton("Отмена", null).show()
        return true
    }

    private fun start(sample: Boolean, sure: Boolean = false) {
        val i = info ?: return
        if (!sure && notVr { start(sample, true) }) return
        val old = if (sample) null else Job.load(this, false)
        if (old != null) {
            AlertDialog.Builder(this).setTitle("Есть незаконченное видео")
                .setMessage("«${old.name}» готово на ${old.percent}%. Если начать новое, оно удалится.")
                .setPositiveButton("Удалить и начать") { _, _ -> old.remove(this, true); start(false, true) }
                .setNegativeButton("Отмена", null).show()
            return
        }
        if (!sample && i.durUs > 600_000_000 && battery()) return
        Job.load(this, true)?.remove(this, true)
        make(Job.dir(this, sample), sample)
        launch(sample)
    }

    /** Записать задание с текущими настройками. */
    private fun make(dir: File, sample: Boolean) {
        val i = info!!
        val from = if (sample) minOf(position(), maxOf(0, i.durUs - 10_000_000)) else cutFrom
        dir.deleteRecursively()
        Job(dir, JSONObject().apply {
            put("uri", uri.toString()); put("name", i.name); put("toVr", toVr); put("ai", ai); put("enhance", enhance); put("full", full)
            put("strength", v<SeekBar>(R.id.strength).progress); put("layout", layout.name); put("srcHalf", srcHalf)
            put("proj", proj.name); put("yaw", yaw.toDouble()); put("pitch", pitch.toDouble()); put("fov", look().fov.toInt()); put("lens", lens().toDouble())
            put("startUs", from); put("endUs", if (sample) from + 10_000_000 else cutTo); put("sample", sample)
        }).apply {
            save()
            if (subsName.isNotEmpty()) subsFile.copyTo(subs, true)
        }
    }

    private fun enqueue(sure: Boolean = false) {
        if (info == null || (!sure && notVr { enqueue(true) })) return
        make(Job.queued(this), false)
        toast("Добавлено в очередь. Выберите следующее видео или нажмите «Запустить очередь»")
        refresh()
    }

    private fun resumeJob() { if (Job.load(this, false) != null) launch(false) }

    private fun launch(sample: Boolean) {
        preview.sleep()
        ConvertService.start(this, sample)
    }

    /** Для длинных видео один раз просим не усыплять приложение, иначе Xiaomi и другие его закроют. */
    @SuppressLint("BatteryLife")
    private fun battery(): Boolean {
        if (prefs.getBoolean("battery", false) || getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) return false
        prefs.edit().putBoolean("battery", true).apply()
        AlertDialog.Builder(this).setTitle("Длинное видео")
            .setMessage("Разрешите работу в фоне без ограничений, иначе телефон может остановить конвертацию. Потом нажмите «Конвертировать» ещё раз. Лучше поставить телефон на зарядку.")
            .setPositiveButton("Разрешить") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            }.setNegativeButton("Не нужно", null).show()
        return true
    }

    private fun cancel() {
        val running = Status.running
        if (!running && Job.load(this, false) == null) { Status.result = null; Status.note = ""; status(); return }
        AlertDialog.Builder(this).setTitle("Отменить конвертацию?").setMessage("Сделанная часть удалится.")
            .setPositiveButton("Отменить") { _, _ ->
                if (Status.running) ConvertService.cancel(this) else { Job.load(this, false)?.remove(this, true); status() }
            }.setNegativeButton("Нет", null).show()
    }

    private var wasRunning = false

    @SuppressLint("SetTextI18n")
    private fun head() {
        v<HudHeader>(R.id.header).status = when {
            Status.running -> if (Status.sample) "ДЕЛАЮ ПРОБУ" else "КОНВЕРТИРУЮ"
            Status.result != null -> "ГОТОВО"
            Job.load(this, false) != null -> "НА ПАУЗЕ"
            uri == null -> "ВЫБЕРИТЕ ВИДЕО"
            info == null -> "ОТКРЫВАЮ"
            else -> "ВИДЕО ЗАГРУЖЕНО"
        }
    }

    private fun status() {
        val run = Status.running
        val job = if (run) null else Job.load(this, false)
        val ready = Status.result
        show(R.id.jobBox, run || job != null || ready != null || Status.note.isNotEmpty())
        val title = v<TextView>(R.id.jobTitle)
        val text = v<TextView>(R.id.jobText)
        val bar = v<HudGauge>(R.id.jobBar)
        show(R.id.jobBar, run || (job != null && ready == null))
        show(R.id.pause, (run && !Status.sample) || (!run && job != null))
        show(R.id.cancel, run || job != null)
        show(R.id.openResult, !run && ready != null)
        show(R.id.otherPlayer, !run && ready != null)
        show(R.id.shareResult, !run && ready != null)
        val pause = v<Button>(R.id.pause)
        pause.isEnabled = true
        pause.text = if (run) "Пауза" else "Продолжить"
        when {
            run -> {
                title.text = if (Status.sample) "Проба 10 секунд" else "Конвертирую: ${Status.name}"
                bar.set(Status.percent, true, Status.speed, Status.left)
                text.text = Status.phase +
                    Job.queue(this).size.let { if (it == 0) "" else "\nЕщё в очереди: $it" }
            }
            ready != null -> {
                title.text = if (Status.sample) "Проба готова" else "Готово"
                text.text = "Галерея → Movies → VR Видео" + Status.batch.joinToString("") { "\n$it" } + (if (Status.note.isEmpty()) "" else "\n${Status.note}") +
                    (job?.let { "\nНа паузе: ${it.name}, ${it.percent}%" } ?: "")
            }
            job != null -> {
                title.text = if (job.error.isEmpty()) "На паузе" else "Остановилось"
                bar.set(job.percent, false, "", "")
                text.text = "${job.name} · ${job.percent}%" + if (job.error.isEmpty()) "" else "\n${job.error}"
            }
            else -> { title.text = "Не получилось"; text.text = Status.note }
        }
        head()
        if (run != wasRunning) {
            wasRunning = run
            refresh()
            if (!run) render()
        }
    }

    private fun send(action: String) {
        val u = Status.result ?: return
        val i = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (action == Intent.ACTION_VIEW) i.setDataAndType(u, "video/mp4") else i.setType("video/mp4").putExtra(Intent.EXTRA_STREAM, u)
        runCatching { startActivity(Intent.createChooser(i, if (action == Intent.ACTION_VIEW) "Открыть в плеере" else "Отправить")) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun size(b: Long) = if (b > 1_000_000_000) "%.1f ГБ".format(b / 1e9) else "${b / 1_000_000} МБ"
    private fun clock(s: Long) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
