package com.vrvideo.app

import java.io.DataInputStream
import java.io.File
import java.io.InputStream

/**
 * Нейросеть глубины хранится в приложении вдвое меньше: крупные слои — по байту на число с общим множителем на строку.
 * При первом запуске собираем из них обычный файл .tflite, дальше он просто лежит готовый.
 */
object Weights {
    /** @return сколько байт записано */
    fun unpack(from: InputStream, to: File) = DataInputStream(from.buffered(1 shl 16)).use { d ->
        val size = d.readInt()
        val layers = d.readInt()
        to.outputStream().buffered(1 shl 16).use { out ->
            fun copy() = ByteArray(d.readInt()).let { d.readFully(it); out.write(it) }
            repeat(layers) {
                copy() // всё, что между крупными слоями, лежит без изменений
                val n = d.readInt()
                val rows = d.readInt()
                val scale = FloatArray(rows) { d.readFloat() }
                val line = ByteArray(n / rows)
                val half = ByteArray(line.size * 2)
                for (s in scale) {
                    val table = IntArray(256) { toHalf(it.toByte() * s) }
                    d.readFully(line)
                    for (i in line.indices) {
                        val h = table[line[i].toInt() and 255]
                        half[i * 2] = h.toByte()
                        half[i * 2 + 1] = (h shr 8).toByte()
                    }
                    out.write(half)
                }
            }
            copy()
        }
        size.toLong()
    }

    /** Число половинной точности (16 бит) с округлением к чётному. */
    private fun toHalf(v: Float): Int {
        val b = v.toRawBits()
        val sign = b ushr 16 and 0x8000
        val a = b and 0x7FFFFFFF
        if (a >= 0x47800000) return sign or 0x7C00
        if (a < 0x38800000) { // очень маленькие
            return sign or Math.rint(Float.fromBits(a) * 16777216.0).toInt()
        }
        val r = a - 0x38000000
        val h = r ushr 13
        val rest = r and 0x1FFF
        return sign or if (rest > 0x1000 || rest == 0x1000 && h and 1 == 1) h + 1 else h
    }
}
