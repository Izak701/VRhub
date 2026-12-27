package com.vrvideo.app

import android.content.SharedPreferences

/** Набор настроек под свои очки и глаза: размер, расстояние, линзы, сила 3D. */
class Profile(val size: Float, val gap: Float, val optics: Float, val strength: Int)

object Profiles {
    const val COUNT = 4

    /** null — этим профилем ещё не пользовались. */
    fun load(p: SharedPreferences, n: Int): Profile? = if (!p.contains("p$n.size")) null else Profile(
        p.getFloat("p$n.size", 100f), p.getFloat("p$n.gap", Glasses.GAP), p.getFloat("p$n.optics", 30f), p.getInt("p$n.strength", 50)
    )

    fun save(p: SharedPreferences, n: Int, a: Profile) = p.edit()
        .putFloat("p$n.size", a.size).putFloat("p$n.gap", a.gap).putFloat("p$n.optics", a.optics).putInt("p$n.strength", a.strength).apply()

    /** Последний выбранный профиль: у панорам и у плоского видео свой. */
    fun chosen(p: SharedPreferences, pano: Boolean) = p.getInt(if (pano) "profile.pano" else "profile.flat", 1)
    fun choose(p: SharedPreferences, pano: Boolean, n: Int) = p.edit().putInt(if (pano) "profile.pano" else "profile.flat", n).apply()
}
