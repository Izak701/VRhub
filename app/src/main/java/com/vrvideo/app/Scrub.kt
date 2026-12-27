package com.vrvideo.app

import kotlin.math.abs

/** Перемотка стиком: чем дальше отклонён, тем быстрее; от упора до упора длинный фильм проходит за минуту. */
object Scrub {
    /** Сколько миллисекунд видео пройти за dt секунд; x — отклонение стика -1..1. */
    fun step(x: Float, length: Int, dt: Float): Float = x * abs(x) * (length / 60f).coerceIn(5_000f, 120_000f) * dt
}

/** Стик или крестовина как кнопки: один шаг сразу, при удержании — повтор. */
class Stepper {
    private var from = 0L
    private var last = 0L
    private var armed = false

    /** Меню только что открыли: стик, который уже отклонён, сначала должен вернуться в середину. */
    fun reset() { armed = false; from = 0 }

    /** @param far отклонение 0..1, now в мс; true — пора сделать шаг */
    fun step(far: Float, now: Long): Boolean {
        if (far < 0.5f) { if (far < 0.3f) armed = true; from = 0; return false }
        if (!armed) return false
        if (from == 0L) { from = now; last = now; return true }
        if (now - from < 400 || now - last < 110) return false
        last = now
        return true
    }
}
