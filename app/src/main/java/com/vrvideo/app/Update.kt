package com.vrvideo.app

import android.app.ActivityManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore.Downloads
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Обновление из облака. Сборка на GitHub кладёт в выпуск APK и update.json:
 * {"code":16,"name":"2.3","url":"https://…/VR_Video.apk","sha256":"…","notes":"что нового"}
 */
object Update {
    private const val APK = "application/vnd.android.package-archive"
    private const val NAME = "VR Video"
    private const val FEED = "https://github.com/Izak701/VRhub/releases/latest/download/update.json"

    class Found(val code: Long, val name: String, val url: String, val sha: String, val notes: String)

    var found: Found? = null; private set
    var text = ""; private set // что происходит или почему не вышло
    var busy = false; private set
    var file: Uri? = null; private set // скачанный установщик
    var listener: (() -> Unit)? = null
    private var checked = false
    private val main = Handler(Looper.getMainLooper())

    fun mine(c: Context) = c.packageManager.getPackageInfo(c.packageName, 0)

    private fun say(s: String, work: Boolean) = main.post { text = s; busy = work; listener?.invoke() }

    /** byHand — нажали «Проверить»: тогда говорим и о том, что нового нет или нет связи. */
    fun check(c: Context, byHand: Boolean) {
        if (busy || checked && !byHand) return
        val first = !checked
        checked = true
        busy = true
        if (byHand) { text = "Проверяю…"; listener?.invoke() }
        val app = c.applicationContext
        thread {
            if (first) clean(app)
            val r = runCatching {
                feed()
            }
            r.exceptionOrNull()?.let { Log.w("VRVideo", "update", it) }
            main.post {
                r.getOrNull()?.let { found = if (it.code > mine(app).longVersionCode) it else null }
                text = when {
                    found != null || !byHand -> ""
                    r.isSuccess -> "Стоит самая новая версия"
                    r.exceptionOrNull() is NoFeed -> "В облаке пока нет выпусков"
                    else -> "Нет связи с облаком. Проверьте интернет"
                }
                busy = false
                listener?.invoke()
            }
        }
    }

    private fun feed() = JSONObject(open(FEED).inputStream.use { it.bufferedReader().readText() }).let {
        Found(it.getLong("code"), it.getString("name"), it.getString("url"), it.getString("sha256"), it.optString("notes"))
    }

    private class NoFeed : IOException()

    private fun open(u: String) = (URL(u).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("Accept-Encoding", "identity") // иначе не узнать размер
        if (responseCode == 404) throw NoFeed()
        if (responseCode != 200) throw IOException("HTTP $responseCode")
    }

    /** Скачать и показать обычное окно Android «Установить?». Второе нажатие открывает окно снова, без скачивания. */
    fun install(c: Context) {
        val f = found ?: return
        if (busy) return
        val app = c.applicationContext
        file?.let { ask(app, it); return }
        busy = true
        thread {
            var to: Uri? = null
            try {
                // общая папка «Загрузки»: оттуда файл может прочитать установщик
                val u = app.contentResolver.insert(Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(Downloads.DISPLAY_NAME, "$NAME ${f.name}.apk")
                    put(Downloads.MIME_TYPE, APK)
                    put(Downloads.IS_PENDING, 1)
                }) ?: throw IOException("нет доступа к памяти телефона")
                to = u
                app.contentResolver.openOutputStream(u)!!.use { o -> download(app, f, o) { say("Скачиваю · $it%", true) } }
                app.contentResolver.update(u, ContentValues().apply { put(Downloads.IS_PENDING, 0) }, null, null)
                main.post { file = u; ask(app, u) }
            } catch (e: Exception) {
                Log.e("VRVideo", "update", e)
                to?.let { runCatching { app.contentResolver.delete(it, null, null) } }
                say("Не получилось обновить: ${e.message ?: e.javaClass.simpleName}", false)
            }
        }
    }

    /** Скачать APK в несколько потоков, сверить контрольную сумму и отдать в [o]. */
    private fun download(c: Context, f: Found, o: OutputStream, percent: (Long) -> Unit) {
        val file = File(c.cacheDir, "update.apk")
        try {
            var shown = -1L
            FastDownload.run(f.url, file, "VRVideo") { got, all -> val p = if (all > 0) got * 100 / all else 0; if (p != shown) { shown = p; percent(p) } }
            val sum = MessageDigest.getInstance("SHA-256")
            val b = ByteArray(1 shl 16)
            fun each(go: (Int) -> Unit) = file.inputStream().use { i -> while (true) { val n = i.read(b); if (n < 0) break; go(n) } }
            each { sum.update(b, 0, it) }
            if (!sum.digest().joinToString("") { "%02x".format(it) }.equals(f.sha, true)) throw IOException("файл скачался с ошибкой")
            each { o.write(b, 0, it) }
        } finally { file.delete() }
    }

    // ---------- в фоне, без окон ----------

    /** Проверять два раза в сутки по Wi‑Fi. Ставить без вопроса Android умеет с версии 12. */
    fun schedule(c: Context) {
        val jobs = c.getSystemService(JobScheduler::class.java)
        if (Build.VERSION.SDK_INT < 31 || jobs.getPendingJob(1) != null) return
        jobs.schedule(JobInfo.Builder(1, ComponentName(c, UpdateJob::class.java)).setPeriodic(12 * 3600_000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).setPersisted(true).build())
    }

    /** Установка закрывает приложение, поэтому не во время просмотра и не во время конвертации. */
    private fun inUse() = ActivityManager.RunningAppProcessInfo().let { ActivityManager.getMyMemoryState(it); it.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE } || Status.running

    fun quiet(c: Context) {
        if (Build.VERSION.SDK_INT < 31 || busy || inUse() || !c.packageManager.canRequestPackageInstalls()) return
        val f = feed()
        val prefs = c.getSharedPreferences("update", Context.MODE_PRIVATE)
        // прошивка могла отказать: ту же версию второй раз не качаем, её предложит карточка на главном экране
        if (f.code <= mine(c).longVersionCode || prefs.getLong("tried", 0) == f.code) return
        val pi = c.packageManager.packageInstaller
        pi.mySessions.forEach { runCatching { pi.abandonSession(it.sessionId) } }
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        })
        try {
            pi.openSession(id).use { s ->
                s.openWrite("app.apk", 0, -1).use { o -> download(c, f, o) {}; s.fsync(o) }
                if (inUse()) throw IOException("приложение открыли, пока качалось")
                prefs.edit().putLong("tried", f.code).commit()
                // ответ никто не слушает: если Android всё-таки хочет спросить, в фоне молчим
                s.commit(PendingIntent.getBroadcast(c, id, Intent("quiet").setPackage(c.packageName), PendingIntent.FLAG_MUTABLE).intentSender)
            }
        } catch (e: Exception) {
            runCatching { pi.abandonSession(id) }
            throw e
        }
    }

    private fun ask(c: Context, u: Uri) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, APK).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val shown = runCatching { c.startActivity(i) }.isSuccess
        say(if (shown) "Скачано. Подтвердите установку в окне Android" else "Откройте файл «$NAME» в папке «Загрузки»", false)
    }

    /** Установщики прошлых обновлений больше не нужны. */
    private fun clean(c: Context) = runCatching {
        c.contentResolver.delete(Downloads.EXTERNAL_CONTENT_URI, "${Downloads.DISPLAY_NAME} LIKE ? AND ${Downloads.OWNER_PACKAGE_NAME} = ?", arrayOf("$NAME %", c.packageName))
    }
}

class UpdateJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        thread {
            runCatching { Update.quiet(applicationContext) }.exceptionOrNull()?.let { Log.w("VRVideo", "update", it) }
            jobFinished(p, false)
        }
        return true
    }
    override fun onStopJob(p: JobParameters) = false
}
