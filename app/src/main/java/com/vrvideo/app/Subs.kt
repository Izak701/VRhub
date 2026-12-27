package com.vrvideo.app

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Одна реплика: время в микросекундах. */
class Cue(val from: Long, val to: Long, val text: String)

/** Субтитры SRT, VTT, ASS/SSA. */
class Subs(cues: List<Cue>) {
    val cues = cues.filter { it.text.isNotBlank() && it.to > it.from }.sortedBy { it.from }

    /** Что показывать в этот момент; пусто — ничего. */
    fun at(us: Long): String {
        var lo = 0
        var hi = cues.size
        while (lo < hi) { val m = (lo + hi) / 2; if (cues[m].from <= us) lo = m + 1 else hi = m }
        // одновременно могут идти несколько реплик
        return cues.subList(maxOf(0, lo - 4), lo).filter { us < it.to }.joinToString("\n") { it.text }
    }

    fun toSrt() = cues.joinToString("\n\n") { "0\n${stamp(it.from)} --> ${stamp(it.to)}\n${it.text}" }

    companion object {
        private val TIME = Regex("(?:(\\d+):)?(\\d+):(\\d+)[.,](\\d+)")

        fun parse(bytes: ByteArray): Subs {
            val s = decode(bytes).replace("\r\n", "\n").replace('\r', '\n')
            return Subs(if ("[Events]" in s) ass(s) else srt(s))
        }

        /** Старые русские субтитры часто в windows-1251. */
        private fun decode(b: ByteArray): String {
            if (b.size > 1 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, Charsets.UTF_16LE).drop(1)
            if (b.size > 1 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, Charsets.UTF_16BE).drop(1)
            return try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString().removePrefix("\uFEFF")
            } catch (_: java.nio.charset.CharacterCodingException) { String(b, Charset.forName("windows-1251")) }
        }

        private fun srt(s: String) = s.split(Regex("\n[ \t]*\n+")).mapNotNull { block ->
            val lines = block.trim('\n').lines()
            val i = lines.indexOfFirst { "-->" in it }
            if (i < 0) return@mapNotNull null
            val t = lines[i].split("-->")
            Cue(time(t[0]) ?: return@mapNotNull null, time(t[1]) ?: return@mapNotNull null, clean(lines.drop(i + 1).joinToString("\n")))
        }

        private fun ass(s: String): List<Cue> {
            val format = s.substringAfter("[Events]").lines().firstOrNull { it.startsWith("Format:") }
                ?.substringAfter(":")?.split(",")?.map { it.trim() } ?: return emptyList()
            val a = format.indexOf("Start")
            val b = format.indexOf("End")
            return s.lines().filter { it.startsWith("Dialogue:") }.mapNotNull { l ->
                val f = l.substringAfter(":").split(",", limit = format.size)
                if (a < 0 || b < 0 || f.size < format.size) null
                else Cue(time(f[a]) ?: return@mapNotNull null, time(f[b]) ?: return@mapNotNull null, clean(f.last()))
            }
        }

        fun clean(s: String) = s.replace(Regex("\\{[^}]*\\}|<[^>]*>"), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").trim()

        private fun time(s: String): Long? = TIME.find(s)?.destructured?.let { (h, m, sec, f) ->
            ((h.ifEmpty { "0" }.toLong() * 60 + m.toLong()) * 60 + sec.toLong()) * 1_000_000 + f.padEnd(6, '0').take(6).toLong()
        }

        private fun stamp(us: Long) = "%02d:%02d:%02d,%03d".format(us / 3_600_000_000, us / 60_000_000 % 60, us / 1_000_000 % 60, us / 1000 % 1000)

        /** Реплики из дорожки внутри видео: конца у них нет, считаем по длине текста и по следующей. */
        fun fromTrack(starts: List<Pair<Long, String>>) = Subs(starts.sortedBy { it.first }.let { l ->
            l.mapIndexed { i, (t, s) ->
                val read = (1_200_000L + s.length * 65_000L).coerceAtMost(7_000_000)
                Cue(t, minOf(t + read, l.getOrNull(i + 1)?.first ?: Long.MAX_VALUE), clean(s))
            }
        })
    }
}
