package com.vrvideo.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Одно задание. Хранится на диске, поэтому переживает закрытие приложения и перезагрузку. */
class Job(val dir: File, val j: JSONObject) {
    val uri: Uri get() = Uri.parse(j.getString("uri"))
    val name: String get() = j.getString("name")
    val toVr: Boolean get() = j.getBoolean("toVr")
    val ai: Boolean get() = j.getBoolean("ai")
    val full: Boolean get() = j.getBoolean("full")
    val strength: Int get() = j.getInt("strength")
    val layout: Layout get() = Layout.valueOf(j.getString("layout"))
    val srcHalf: Boolean get() = j.getBoolean("srcHalf")
    // заданий из версии 1.0 эти поля не касаются — там только плоское 3D
    val proj: Proj get() = Proj.valueOf(j.optString("proj", "FLAT"))
    val look: Look get() = Look(j.optDouble("yaw", 0.0).toFloat(), j.optDouble("pitch", 0.0).toFloat(), j.optInt("fov", 90).toFloat(),
        j.optDouble("lens", if (proj == Proj.FISH) 190.0 else 0.0).toFloat())
    /** Обычный выгнутый кадр: только выпрямить. */
    val straighten: Boolean get() = !toVr && proj == Proj.FLAT && layout == Layout.MONO
    val enhance: Boolean get() = j.optBoolean("enhance")
    val startUs: Long get() = j.getLong("startUs")
    val endUs: Long get() = j.getLong("endUs")
    val sample: Boolean get() = j.getBoolean("sample")

    var outUri: String by Str("outUri")
    var stat: String by Str("stat")
    var error: String by Str("error")
    var audioReady: Boolean by Bool("audioReady")
    var videoReady: Boolean by Bool("videoReady")
    var percent: Int
        get() = j.optInt("percent")
        set(v) = synchronized(j) { j.put("percent", v); Unit }

    /** Субтитры, которые надо вписать в видео. */
    val subs get() = File(dir, "subs")
    val index get() = File(dir, "index")
    val audio get() = File(dir, "audio")

    // пишут два потока: рабочий и поток кодировщика
    fun save() = synchronized(j) {
        dir.mkdirs()
        val t = File(dir, "job.tmp")
        t.writeText(j.toString())
        t.renameTo(File(dir, "job.json"))
        Unit
    }

    fun setTrack(key: String, c: TrackCfg?): Unit = synchronized(j) {
        j.put(key, if (c == null) JSONObject.NULL else JSONObject().apply {
            put("mime", c.mime); put("w", c.width); put("h", c.height); put("rate", c.sampleRate); put("ch", c.channels)
            put("csd", JSONArray(c.csd.map { Base64.encodeToString(it, Base64.NO_WRAP) }))
        })
        Unit
    }

    fun track(key: String): TrackCfg? = j.optJSONObject(key)?.let { o ->
        val a = o.getJSONArray("csd")
        TrackCfg(
            o.getString("mime"), List(a.length()) { Base64.decode(a.getString(it), Base64.NO_WRAP) },
            o.getInt("w"), o.getInt("h"), o.getInt("rate"), o.getInt("ch")
        )
    }

    /** Android удаляет незаконченные видео через неделю; повторная пометка отсчитывает её заново. */
    fun keepDraft(c: Context) {
        if (outUri.isNotEmpty()) runCatching {
            c.contentResolver.update(Uri.parse(outUri), ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 1) }, null, null)
        }
    }

    /** Убрать задание; deleteOut — вместе с недоделанным видео. */
    fun remove(c: Context, deleteOut: Boolean) {
        if (deleteOut && outUri.isNotEmpty()) runCatching { c.contentResolver.delete(Uri.parse(outUri), null, null) }
        dir.deleteRecursively()
    }

    private class Str(val k: String) {
        operator fun getValue(t: Job, p: Any?): String = t.j.optString(k)
        operator fun setValue(t: Job, p: Any?, v: String) = synchronized(t.j) { t.j.put(k, v); Unit }
    }

    private class Bool(val k: String) {
        operator fun getValue(t: Job, p: Any?): Boolean = t.j.optBoolean(k)
        operator fun setValue(t: Job, p: Any?, v: Boolean) = synchronized(t.j) { t.j.put(k, v); Unit }
    }

    companion object {
        /** Проба лежит отдельно и не трогает приостановленный фильм. */
        fun dir(c: Context, sample: Boolean) = File(c.filesDir, if (sample) "sample" else "job")

        fun load(c: Context, sample: Boolean) = read(dir(c, sample))

        private fun read(d: File): Job? = runCatching { Job(d, JSONObject(File(d, "job.json").readText())) }.getOrNull()

        /** Место для нового задания в очереди. */
        fun queued(c: Context) = File(c.filesDir, "queue/${System.currentTimeMillis()}")

        fun queue(c: Context): List<Job> = File(c.filesDir, "queue").listFiles().orEmpty().sortedBy { it.name }.mapNotNull { read(it) }

        /** Первое задание из очереди становится текущим. */
        fun next(c: Context): Job? {
            val q = queue(c).firstOrNull() ?: return null
            val d = dir(c, false)
            d.deleteRecursively()
            return if (q.dir.renameTo(d)) read(d) else null
        }
    }
}
