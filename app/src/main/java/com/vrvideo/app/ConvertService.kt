package com.vrvideo.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/** Что сейчас происходит — экран и уведомление читают отсюда. Менять только в главном потоке. */
object Status {
    var running = false
    var sample = false
    var phase = ""
    var percent = 0
    var left = "" // осталось времени
    var speed = ""
    var result: Uri? = null
    var width = 0 // размер и вид готового видео — для просмотра
    var height = 0
    var sbs = false
    var half = false
    var note = ""
    var name = ""
    val batch = ArrayList<String>() // что уже сделала очередь
    var listener: (() -> Unit)? = null
}

/** Конвертация в фоне: работает при выключенном экране, пауза и сбой не теряют сделанное. */
class ConvertService : Service() {
    companion object {
        private const val CH = "convert"
        private const val ID = 1
        private const val RUN = "run"
        private const val PAUSE = "pause"
        private const val CANCEL = "cancel"

        fun start(c: Context, sample: Boolean) {
            c.startForegroundService(Intent(c, ConvertService::class.java).setAction(RUN).putExtra("sample", sample))
        }
        fun pause(c: Context) { if (Status.running) c.startService(Intent(c, ConvertService::class.java).setAction(PAUSE)) }
        fun cancel(c: Context) { if (Status.running) c.startService(Intent(c, ConvertService::class.java).setAction(CANCEL)) }
    }

    private val main = Handler(Looper.getMainLooper())
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var stopping = false
    private var cancelled = false
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm.createNotificationChannel(NotificationChannel(CH, "Конвертация", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        when (i?.action) {
            PAUSE -> { stopping = true; if (!Status.running) stopSelf() }
            CANCEL -> { cancelled = true; stopping = true; if (!Status.running) stopSelf() }
            else -> { // RUN или перезапуск системой после выгрузки (i == null)
                try {
                    startForeground(ID, notification("Запускаю…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } catch (_: Exception) { // из фона запускать нельзя — продолжит кнопка в приложении
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (Status.running) return START_STICKY
                val sample = i?.getBooleanExtra("sample", false) ?: false
                val job = Job.load(this, sample)
                // сам продолжает только то, что прервала система, а не пауза или ошибка
                if (job == null || (i == null && !job.j.optBoolean("active"))) finish(null) else work(job)
            }
        }
        return if (stopping) START_NOT_STICKY else START_STICKY
    }

    private fun work(job: Job) {
        val again = Status.running // следующее из очереди: блокировка сна и список готового остаются
        stopping = false
        cancelled = false
        Status.apply { running = true; sample = job.sample; phase = "Запускаю"; percent = job.percent; left = ""; speed = ""; result = null; note = ""; name = job.name; if (!again) batch.clear() }
        if (!again) lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vrvideo:convert").apply { acquire() }
        Status.listener?.invoke()
        thread(name = "convert", priority = Thread.NORM_PRIORITY) {
            var out: Uri? = null
            var error: Throwable? = null
            try {
                job.error = ""
                job.j.put("active", true)
                job.save()
                val eta = Eta()
                val care = Care(this, { stopping }) { w -> main.post { update(w, job.percent, "", "") } }
                var shown = 0L
                out = Converter(this, job, { care.gate(); stopping }) { phase, done, fps ->
                    val now = SystemClock.elapsedRealtime()
                    if (now - shown > 700) {
                        shown = now
                        val video = phase.startsWith("Делаю")
                        val left = if (video) eta.left(done, now) else ""
                        val speed = if (video) "%.0f к/с".format(fps) else ""
                        val p = (done * 100).toInt()
                        if (video && p != job.percent) { job.percent = p; job.save() }
                        main.post { update(phase, p, left, speed) }
                    }
                }.run()
            } catch (_: Stopped) {
            } catch (e: Throwable) {
                Log.e("VRVideo", "convert", e)
                error = e
            }
            if (out == null) runCatching {
                job.j.put("active", false)
                job.error = error?.let { e -> e.message?.takeIf { it.any { c -> c in 'а'..'я' } } ?: "Сбой: ${e.javaClass.simpleName} ${e.message ?: ""}" } ?: ""
                job.save()
            }
            main.post { done(job, out) }
        }
    }

    private fun update(phase: String, p: Int, left: String, speed: String) {
        if (!Status.running) return
        Status.phase = phase; Status.percent = p; Status.left = left; Status.speed = speed
        nm.notify(ID, notification("$phase · $p%" + listOf(if (left.isEmpty()) "" else "ещё $left", speed).filter { it.isNotEmpty() }.joinToString("") { " · $it" }, p, true))
        Status.listener?.invoke()
    }

    private fun done(job: Job, out: Uri?) {
        val noSound = job.j.optString("noSound")
        if (out != null) {
            Status.result = out
            job.track("video")?.let { Status.width = it.width; Status.height = it.height }
            Status.sbs = job.toVr
            Status.name = job.name
            Status.half = !job.full
            Status.note = listOf(
                if (job.stat.isEmpty()) "" else "Скорость: ${job.stat}",
                if (noSound.isEmpty()) "" else "Без звука: телефон не понимает формат «$noSound»"
            ).filter { it.isNotEmpty() }.joinToString("\n")
            job.remove(this, false)
        } else if (!cancelled && !job.sample) {
            job.keepDraft(this) // пауза или сбой: сделанное ждёт продолжения
        } else if (cancelled || (job.sample && job.error.isEmpty())) {
            job.remove(this, true)
        } else if (job.sample) {
            Status.note = job.error
            job.remove(this, true)
        }
        val failed = !cancelled && job.error.isNotEmpty()
        val more = Job.queue(this).isNotEmpty()
        if (!job.sample && (out != null || failed) && (more || Status.batch.isNotEmpty())) Status.batch += if (failed) "✕ ${job.name}: ${job.error}" else "✓ ${job.name}"
        if (!job.sample && (out != null || failed) && more) {
            if (failed) job.remove(this, true) // остальные видео не должны ждать из-за одного
            Job.next(this)?.let { work(it); return }
        }
        finish(
            when {
                out != null -> if (job.sample) "Проба готова" else "Готово: ${job.name}"
                !cancelled && job.error.isNotEmpty() -> job.error
                else -> null
            }
        )
    }

    private fun finish(text: String?) {
        Status.running = false
        lock?.let { if (it.isHeld) it.release() }
        lock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (text != null) nm.notify(ID + 1, notification(text))
        stopSelf()
        Status.listener?.invoke()
    }

    override fun onDestroy() {
        stopping = true
        super.onDestroy()
    }

    private fun notification(text: String, percent: Int = -1, running: Boolean = false): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CH).setSmallIcon(R.drawable.ic_stat).setContentTitle("VR Видео").setContentText(text)
            .setContentIntent(open).setOnlyAlertOnce(true).setColor(getColor(R.color.accent)).setOngoing(running).setAutoCancel(!running)
        if (percent >= 0) b.setProgress(100, percent, false)
        if (running && !Status.sample) b.addAction(
            Notification.Action.Builder(
                null, "Пауза",
                PendingIntent.getService(this, 1, Intent(this, ConvertService::class.java).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE)
            ).build()
        )
        return b.build()
    }

    /** Сколько осталось — по скорости за последние минуты, а не с самого начала. */
    private class Eta {
        private val points = ArrayDeque<Pair<Long, Float>>()
        fun left(done: Float, now: Long): String {
            points.addLast(now to done)
            while (points.size > 2 && now - points.first().first > 120_000) points.removeFirst()
            val (t, d) = points.first()
            if (now - t < 8_000 || done <= d) return ""
            return time(((1 - done) / (done - d) * (now - t) / 1000).toLong())
        }
    }
}

fun time(sec: Long): String = when {
    sec >= 3600 -> "${sec / 3600} ч ${sec % 3600 / 60} мин"
    sec >= 60 -> "${sec / 60} мин"
    else -> "$sec сек"
}
