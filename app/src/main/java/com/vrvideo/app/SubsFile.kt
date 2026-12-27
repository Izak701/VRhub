package com.vrvideo.app

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer

/** Субтитры, вшитые в видео отдельной дорожкой. */
object SubsFile {
    private val TEXT = setOf("application/x-subrip", "text/3gpp-tt", "text/x-ssa", "text/vtt")

    /** @return номер дорожки и подпись для выбора */
    fun tracks(c: Context, uri: Uri): List<Pair<Int, String>> {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(c, uri, null)
            (0 until ex.trackCount).filter { ex.getTrackFormat(it).mime in TEXT }.mapIndexed { n, i ->
                val lang = runCatching { ex.getTrackFormat(i).getString(MediaFormat.KEY_LANGUAGE) }.getOrNull()
                i to "Из видео: дорожка ${n + 1}" + (if (lang.isNullOrEmpty() || lang == "und") "" else " ($lang)")
            }
        } catch (_: Exception) { emptyList() } finally { ex.release() }
    }

    fun read(c: Context, uri: Uri, track: Int): Subs {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(c, uri, null)
            val mime = ex.getTrackFormat(track).mime
            ex.selectTrack(track)
            val b = ByteBuffer.allocate(1 shl 16)
            val out = ArrayList<Pair<Long, String>>()
            while (true) {
                b.clear()
                val n = ex.readSampleData(b, 0)
                if (n < 0) break
                var s = if (mime == "text/3gpp-tt") { // первые два байта — длина текста
                    val len = if (n >= 2) b.getShort(0).toInt() and 0xFFFF else 0
                    String(b.array(), 2, minOf(len, maxOf(0, n - 2)))
                } else String(b.array(), 0, n)
                if (mime == "text/x-ssa") s = s.substringAfterLast(",,")
                out += ex.sampleTime to s
                ex.advance()
            }
            return Subs.fromTrack(out)
        } finally { ex.release() }
    }
}
