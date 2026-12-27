package com.vrvideo.app

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.atan
import kotlin.math.tan

/** Плоское 3D, полусфера, полная сфера круглый кадр «рыбьего глаза» (у VR-камер обычно 190°)
 * или сфера, разложенная на грани куба (EAC, так отдаёт YouTube). */
enum class Proj(val span: Int) { FLAT(0), P180(180), P360(360), FISH(190), EAC(360) }

/**
 * Куда смотрит «камера»: градусы вправо, вверх и угол обзора по горизонтали.
 * lens — объектив: у «рыбьего глаза» полный угол круга, у плоского кадра сила выпрямления (угол на половину короткой стороны).
 */
class Look(val yaw: Float, val pitch: Float, val fov: Float, val lens: Float) {
    fun vertical(aspect: Float) = Math.toDegrees(2 * atan(tan(Math.toRadians(fov / 2.0)) / aspect)).toFloat()
}

object Pano {
    /** Самая частая раскладка для панорамы такой формы. */
    fun layoutByShape(p: Proj, w: Int, h: Int): Layout {
        val r = w.toFloat() / h
        return if (p == Proj.EAC) Layout.MONO else if (p != Proj.P360) when { r < 0.75f -> Layout.OU; r < 1.4f -> Layout.MONO; else -> Layout.SBS }
        else when { r < 1.4f -> Layout.OU; r > 3f -> Layout.SBS; else -> Layout.MONO }
    }

    /** Размер готового кадра 16:9 — столько, сколько деталей реально есть в панораме. */
    fun outSize(w: Int, l: Layout, p: Proj, fov: Float): Pair<Int, Int> {
        val eye = if (l == Layout.SBS) w / 2 else w
        val detail = eye * fov / (if (p == Proj.EAC) 270 else p.span) // три грани по 90° в ряду
        return when { detail >= 2300 -> 2560 to 1440; detail >= 1300 -> 1920 to 1080; else -> 1280 to 720 }
    }

    /**
     * Метки панорамы внутри MP4/MOV: их ставят VR-камеры и монтажные программы.
     * @return null — меток нет
     */
    fun fromMp4(ch: FileChannel, w: Int, h: Int): Detected? {
        val head = ByteBuffer.allocate(16)
        var at = 0L
        while (at + 8 <= ch.size()) {
            head.clear()
            while (head.hasRemaining()) if (ch.read(head, at + head.position()) < 0) break
            if (head.position() < 8) return null
            var size = head.getInt(0).toLong() and 0xFFFFFFFFL
            val type = String(head.array(), 4, 4, Charsets.ISO_8859_1)
            if (size == 1L) { if (head.position() < 16) return null; size = head.getLong(8) }
            if (size == 0L) size = ch.size() - at
            if (size < 8) return null
            if (type == "moov") {
                if (size > 64_000_000) return null
                val b = ByteBuffer.allocate(size.toInt())
                while (b.hasRemaining()) if (ch.read(b, at + b.position()) < 0) break
                return parse(b.array(), w, h)
            }
            at += size
        }
        return null
    }

    private fun parse(a: ByteArray, w: Int, h: Int): Detected? {
        val s = String(a, Charsets.ISO_8859_1)
        val old = Regex("GSpherical:Spherical>\\s*true", RegexOption.IGNORE_CASE).containsMatchIn(s)
        val sv = s.indexOf("sv3d")
        if (!old && sv < 0) return null
        var p = Proj.P360
        val e = if (sv >= 0) s.indexOf("equi", sv) else -1
        if (e >= 0 && e + 24 <= a.size) { // обрезка слева и справа в долях сферы, 0.32
            val b = ByteBuffer.wrap(a)
            val cut = ((b.getInt(e + 16).toLong() and 0xFFFFFFFFL) + (b.getInt(e + 20).toLong() and 0xFFFFFFFFL)) / 4294967296.0
            if (cut > 0.35) p = Proj.P180
        } else if (sv >= 0 && s.indexOf("mshp", sv) >= 0) p = Proj.P180
        else if (sv >= 0 && s.indexOf("cbmp", sv) >= 0) p = Proj.EAC
        val st = s.indexOf("st3d")
        val mode = if (st >= 0 && st + 8 < a.size) a[st + 8].toInt() else
            when (Regex("GSpherical:StereoMode>\\s*([a-z-]+)").find(s)?.groupValues?.get(1)) {
                "top-bottom" -> 1; "left-right" -> 2; "mono" -> 0; else -> -1
            }
        val l = when (mode) { 0 -> Layout.MONO; 1 -> Layout.OU; 2 -> Layout.SBS; else -> layoutByShape(p, w, h) }
        return Detected(l, false, p)
    }

    /** По имени файла. «Просто 360» в названии мало значит (Xbox 360), поэтому сверяем форму кадра. */
    fun byName(name: String, w: Int, h: Int): Detected? {
        val s = " " + name.substringBeforeLast('.').lowercase().replace(Regex("[^a-z0-9]+"), " ") + " "
        fun has(vararg k: String) = k.any { " $it " in s }
        val r = w.toFloat() / h
        val shape = listOf(0.5f, 1f, 2f, 4f).any { kotlin.math.abs(r / it - 1) < 0.06f }
        val p = when {
            has("vr180", "180vr", "vr 180", "180 vr", "180x180") -> Proj.P180
            has("vr360", "360vr", "vr 360", "360 vr", "360x180") -> Proj.P360
            shape && has("180") -> Proj.P180
            shape && has("360") -> Proj.P360
            else -> return null
        }
        val l = when {
            has("mono") -> Layout.MONO
            has("lr", "sbs", "3dh", "hsbs") -> Layout.SBS
            has("tb", "ou", "3dv", "hou") -> Layout.OU
            else -> layoutByShape(p, w, h)
        }
        return Detected(l, false, p)
    }
}
