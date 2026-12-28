package com.vrvideo.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import org.json.JSONObject

/** Видео из сети (прислал Kino): имя и заголовки, без которых сайт его не отдаст. Помним, чтобы работали очередь и «Недавние». */
object Source {
    private const val MAX = 20
    private fun prefs(c: Context) = c.getSharedPreferences("net", Context.MODE_PRIVATE)
    private fun all(c: Context) = runCatching { JSONObject(prefs(c).getString("list", "{}")!!) }.getOrDefault(JSONObject())

    fun remember(c: Context, uri: Uri, name: String, referer: String, ua: String) {
        val a = all(c)
        a.remove(uri.toString()) // в конец: первые в списке — самые старые
        a.put(uri.toString(), JSONObject().put("name", name).put("referer", referer).put("ua", ua))
        while (a.length() > MAX) a.remove(a.keys().next())
        prefs(c).edit().putString("list", a.toString()).apply()
    }

    fun name(c: Context, uri: Uri) = all(c).optJSONObject(uri.toString())?.optString("name")?.takeIf { it.isNotBlank() }

    fun net(uri: Uri) = uri.scheme == "http" || uri.scheme == "https"

    fun headers(c: Context, uri: Uri): Map<String, String> {
        val j = all(c).optJSONObject(uri.toString()) ?: return emptyMap()
        return listOf("Referer" to "referer", "User-Agent" to "ua").mapNotNull { (h, k) -> j.optString(k).takeIf { it.isNotBlank() }?.let { h to it } }.toMap()
    }
}

fun MediaExtractor.source(c: Context, uri: Uri) = setDataSource(c, uri, if (Source.net(uri)) Source.headers(c, uri) else null)
fun MediaPlayer.source(c: Context, uri: Uri) = if (Source.net(uri)) setDataSource(c, uri, Source.headers(c, uri)) else setDataSource(c, uri)
fun MediaMetadataRetriever.source(c: Context, uri: Uri) = if (Source.net(uri)) setDataSource(uri.toString(), Source.headers(c, uri)) else setDataSource(c, uri)
