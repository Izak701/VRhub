package com.vrvideo.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Последние просмотренные видео: где остановились и какой тип выбран. */
object History {
    private const val MAX = 6

    class Item(val j: JSONObject) {
        val uri: String get() = j.getString("uri")
        val name: String get() = j.getString("name")
        val at: Int get() = j.getInt("at")
        val length: Int get() = j.getInt("length")
    }

    private fun prefs(c: Context) = c.getSharedPreferences("history", Context.MODE_PRIVATE)

    fun list(c: Context): List<Item> = runCatching {
        val a = JSONArray(prefs(c).getString("list", "[]"))
        List(a.length()) { Item(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    fun find(c: Context, uri: String) = list(c).firstOrNull { it.uri == uri }

    /** at и length — в миллисекундах; досмотренное до конца начнётся сначала. */
    fun save(c: Context, uri: String, name: String, at: Int, length: Int) {
        val done = length > 0 && at > length * 0.97
        val j = JSONObject().put("uri", uri).put("name", name).put("at", if (done || at < 10_000) 0 else at).put("length", length)
        val all = listOf(j) + list(c).filter { it.uri != uri }.map { it.j }
        prefs(c).edit().putString("list", JSONArray(all.take(MAX)).toString()).apply()
    }
}
