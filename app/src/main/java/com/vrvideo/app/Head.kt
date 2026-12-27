package com.vrvideo.app

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Куда повёрнута «камера» в панораме. Оси: x вправо, y вверх, z вперёд; матрицы 3×3 по строкам.
 * Палец и джойстик меняют углы, гироскоп добавляет настоящий поворот телефона.
 */
class Head(@Volatile var limit: Boolean) {
    var yaw = 0f; private set
    var pitch = 0f; private set
    private var sensor: FloatArray? = null
    private var ahead = 0f // куда был повёрнут телефон, когда вид выровняли
    private var level = 0f

    /** Повернуть на столько градусов вправо и вверх. */
    @Synchronized
    fun turn(right: Float, up: Float) {
        yaw += right
        if (limit) yaw = yaw.coerceIn(-85f, 85f) else if (yaw > 180) yaw -= 360 else if (yaw < -180) yaw += 360
        pitch = (pitch + up).coerceIn(-85f, 85f)
    }

    /** Смотреть прямо; телефон при этом может быть в любом удобном положении. */
    @Synchronized
    fun center() {
        yaw = 0f; pitch = 0f
        sensor?.let { level(it) }
    }

    /** @param r поворот экрана относительно мира из датчика: x вправо, y вверх, z от экрана к зрителю; null — гироскоп выключен */
    @Synchronized
    fun phone(r: FloatArray?) {
        if (r == null) { sensor = null; return }
        // мир датчика: x и y по земле, z вверх; взгляд — сквозь экран, поэтому z экрана меняет знак
        val h = floatArrayOf(r[0], r[1], -r[2], r[6], r[7], -r[8], r[3], r[4], -r[5])
        if (sensor == null) level(h)
        sensor = h
    }

    private fun level(h: FloatArray) {
        // если телефон лежит, «вперёд» смотрит в пол или потолок — направление берём по верхнему краю экрана
        ahead = when {
            h[5] < -0.95f -> atan2(h[1], h[7])
            h[5] > 0.95f -> atan2(-h[1], -h[7])
            else -> atan2(h[2], h[8])
        }
        level = asin(h[5].coerceIn(-1f, 1f))
    }

    /** Поворот луча из экрана в панораму. */
    @Synchronized
    fun matrix(): FloatArray {
        val s = sensor
        val y = Math.toRadians(yaw.toDouble()).toFloat()
        val p = Math.toRadians(pitch.toDouble()).toFloat()
        return if (s == null) mul(turnY(y), turnX(p)) else mul(turnY(y - ahead), mul(s, turnX(p - level)))
    }

    companion object {
        fun turnY(a: Float) = floatArrayOf(cos(a), 0f, sin(a), 0f, 1f, 0f, -sin(a), 0f, cos(a))
        fun turnX(a: Float) = floatArrayOf(1f, 0f, 0f, 0f, cos(a), sin(a), 0f, -sin(a), cos(a))
        fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> (0..2).sumOf { (a[i / 3 * 3 + it] * b[it * 3 + i % 3]).toDouble() }.toFloat() }
        fun of(look: Look) = mul(turnY(Math.toRadians(look.yaw.toDouble()).toFloat()), turnX(Math.toRadians(look.pitch.toDouble()).toFloat()))
    }
}
