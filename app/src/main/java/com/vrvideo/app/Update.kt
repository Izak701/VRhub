package com.vrvideo.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Обновление из облака. Сборка на GitHub кладёт в выпуск APK и update.json:
 * {"code":16,"name":"2.3","url":"https://…/VR_Video.apk","sha256":"…","notes":"что нового"}
 */
object Update {
    private const val FEED = "https://github.com/Izak701/VRhub/releases/latest/download/update.json"

    class Found(val code: Long, val name: String, val url: String, val sha: String, val notes: String)

    var found: Found? = null; private set
    var text = ""; private set // что происходит или почему не вышло
    var busy = false; private set
    var listener: (() -> Unit)? = null
    private var checked = false
    private val main = Handler(Looper.getMainLooper())

    fun mine(c: Context) = c.packageManager.getPackageInfo(c.packageName, 0)

    private fun say(s: String, work: Boolean) = main.post { text = s; busy = work; listener?.invoke() }

    /** byHand — нажали «Проверить»: тогда говорим и о том, что нового нет или нет связи. */
    fun check(c: Context, byHand: Boolean) {
        if (busy || checked && !byHand) return
        checked = true
        busy = true
        if (byHand) { text = "Проверяю…"; listener?.invoke() }
        val app = c.applicationContext
        thread {
            val r = runCatching {
                val j = JSONObject(open(FEED).inputStream.use { it.bufferedReader().readText() })
                Found(j.getLong("code"), j.getString("name"), j.getString("url"), j.getString("sha256"), j.optString("notes"))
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

    private class NoFeed : IOException()

    private fun open(u: String) = (URL(u).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("Accept-Encoding", "identity") // иначе не узнать размер
        if (responseCode == 404) throw NoFeed()
        if (responseCode != 200) throw IOException("HTTP $responseCode")
    }

    fun install(c: Context) {
        val f = found ?: return
        if (busy) return
        if (!c.packageManager.canRequestPackageInstalls()) {
            say("Разрешите установку из этого приложения, вернитесь и нажмите ещё раз", false)
            runCatching { c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName))) }
            return
        }
        busy = true
        val app = c.applicationContext
        thread {
            val file = File(app.cacheDir, "update.apk")
            try {
                val sum = MessageDigest.getInstance("SHA-256")
                val from = open(f.url)
                val all = from.contentLengthLong
                var got = 0L
                var shown = -1L
                from.inputStream.use { i ->
                    file.outputStream().use { o ->
                        val b = ByteArray(1 shl 16)
                        while (true) {
                            val n = i.read(b)
                            if (n < 0) break
                            o.write(b, 0, n)
                            sum.update(b, 0, n)
                            got += n
                            val p = if (all > 0) got * 100 / all else 0
                            if (p != shown) { shown = p; say("Скачиваю · $p%", true) }
                        }
                    }
                }
                if (!sum.digest().joinToString("") { "%02x".format(it) }.equals(f.sha, true)) throw IOException("файл скачался с ошибкой")
                say("Устанавливаю…", true)
                commit(app, file)
            } catch (e: Exception) {
                Log.e("VRVideo", "update", e)
                say("Не получилось обновить: ${e.message ?: e.javaClass.simpleName}", false)
            } finally {
                file.delete()
            }
        }
    }

    private fun commit(c: Context, file: File) {
        val pi = c.packageManager.packageInstaller
        val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        p.setAppPackageName(c.packageName)
        // Android 12+: следующие обновления ставятся без лишнего вопроса
        if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(p)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, file.length()).use { o -> file.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, UpdateReceiver::class.java), flags).intentSender)
        }
    }

    fun answer(c: Context, i: Intent) {
        when (val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                say("Подтвердите установку", false)
                @Suppress("DEPRECATION")
                val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> say("", false)
            PackageInstaller.STATUS_FAILURE_ABORTED -> say("Установка отменена", false)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                say("Подпись новой версии другая. Удалите приложение и поставьте APK из облака вручную, один раз", false)
            else -> say("Android не установил обновление: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: st}", false)
        }
    }
}

/** Ответ установщика Android. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = Update.answer(c, i)
}
