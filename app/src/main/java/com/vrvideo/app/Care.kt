package com.vrvideo.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock

/** Бережёт телефон при долгой конвертации: ждёт, пока он остынет, и, если попросили, работает только на зарядке. */
class Care(private val c: Context, private val stopping: () -> Boolean, private val say: (String) -> Unit) {
    companion object {
        private const val HOT = 460   // десятые доли °C, батарея
        private const val COOL = 420
        fun chargeOnly(c: Context) = c.getSharedPreferences("ui", Context.MODE_PRIVATE).getBoolean("chargeOnly", false)
        fun setChargeOnly(c: Context, on: Boolean) = c.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("chargeOnly", on).apply()
    }

    private val power = c.getSystemService(PowerManager::class.java)
    private var checked = 0L
    @Volatile private var hotAt = 0L // когда начали остывать; 0 — не перегрет

    /** Причина подождать или null. */
    private fun why(): String? {
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val t = b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val s = power.currentThermalStatus
        val now = SystemClock.elapsedRealtime()
        if (s >= PowerManager.THERMAL_STATUS_SEVERE || t >= HOT) { if (hotAt == 0L) hotAt = now }
        // остыл: нагрев почти прошёл, либо три минуты держится слабый
        else if (hotAt != 0L && t < COOL && (s <= PowerManager.THERMAL_STATUS_LIGHT || now - hotAt > 180_000)) hotAt = 0
        if (hotAt != 0L) return "Телефон горячий, жду, пока остынет"
        if (chargeOnly(c) && (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) == 0) return "Жду зарядку"
        return null
    }

    /** Зовут рабочие потоки перед каждым кадром. Пока ждать не надо, почти ничего не стоит. */
    fun gate() {
        if (hotAt == 0L && SystemClock.elapsedRealtime() - checked < 3000) return
        synchronized(this) {
            while (!stopping()) {
                val w = why()
                checked = SystemClock.elapsedRealtime()
                if (w == null) return
                say(w)
                Thread.sleep(1000)
            }
        }
    }
}
