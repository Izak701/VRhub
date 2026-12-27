package com.vrvideo.app

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Дорожка готового файла. csd: SPS/PPS(/VPS) для видео, AudioSpecificConfig для звука. */
class TrackCfg(
    val mime: String,
    val csd: List<ByteArray>,
    val width: Int = 0,
    val height: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0
)

/**
 * MP4, который пишется сразу на своё место и переживает обрыв.
 * Данные кадров идут в файл, а список кадров — в отдельный маленький индекс. После сбоя хвост
 * обрезается до последнего ключевого кадра. Оглавление (moov) пишется в самом конце.
 * Смещения 64-битные: фильмы больше 4 ГБ не ломаются.
 */
class Mp4File(private val ch: FileChannel, indexFile: File) : AutoCloseable {
    private val index = RandomAccessFile(indexFile, "rw")
    private var pos = 0L

    companion object {
        const val VIDEO = 0
        const val AUDIO = 1
        private const val REC = 24
        private const val HEAD = 48L // ftyp 32 + заголовок mdat 16
    }

    /** Начать заново. */
    fun begin() {
        index.setLength(0)
        ch.truncate(0)
        val b = ByteBuffer.allocate(HEAD.toInt())
        b.putInt(32).put("ftyp".toByteArray()).put("isom".toByteArray()).putInt(0x200)
        for (s in listOf("isom", "iso2", "mp41", "mp42")) b.put(s.toByteArray())
        b.putInt(1).put("mdat".toByteArray()).putLong(16)
        b.flip()
        writeAll(b, 0)
        pos = HEAD
    }

    /**
     * Вернуться к последнему ключевому кадру: он и всё после него отбрасывается.
     * @return время, с которого кодировать дальше, и сколько записей звука осталось; null — начинать заново
     */
    fun recover(): Pair<Long, Int>? {
        val e = read()
        var n = e.size
        val size = ch.size()
        while (n > 0 && e[n - 1].let { it.offset + it.size } > size) n--
        var k = n - 1
        while (k >= 0 && !(e[k].track == VIDEO && e[k].key)) k--
        if (k <= 0 || e.take(k).none { it.track == VIDEO }) return null
        pos = e[k].offset
        ch.truncate(pos)
        index.setLength(k.toLong() * REC)
        index.seek(index.length())
        return e[k].pts to e.subList(0, k).count { it.track == AUDIO }
    }

    /** Продолжить готовый набор кадров без обрезки: осталось дописать только оглавление. */
    fun openComplete() {
        val e = read()
        pos = e.lastOrNull()?.let { it.offset + it.size } ?: HEAD
        ch.truncate(pos)
        index.setLength(e.size.toLong() * REC)
        index.seek(index.length())
    }

    fun audioCount() = read().count { it.track == AUDIO }

    @Synchronized
    fun add(track: Int, data: ByteBuffer, ptsUs: Long, key: Boolean) {
        val size = data.remaining()
        writeAll(data, pos)
        val r = ByteBuffer.allocate(REC)
        r.putLong(ptsUs).putLong(pos).putInt(size).putInt(track or (if (key) 2 else 0))
        index.write(r.array())
        pos += size
    }

    private fun writeAll(b: ByteBuffer, at: Long) {
        var p = at
        while (b.hasRemaining()) p += ch.write(b, p)
    }

    private class Entry(val pts: Long, val offset: Long, val size: Int, flags: Int) {
        val track = flags and 1
        val key = flags and 2 != 0
    }

    private fun read(): List<Entry> {
        val n = (index.length() / REC).toInt()
        val a = ByteArray(n * REC)
        index.seek(0)
        index.readFully(a)
        val b = ByteBuffer.wrap(a)
        return List(n) { Entry(b.long, b.long, b.int, b.int) }
    }

    /** Дописать оглавление. После этого файл открывается любым плеером. */
    fun finish(video: TrackCfg, audio: TrackCfg?) {
        val all = read()
        val v = all.filter { it.track == VIDEO }
        val a = all.filter { it.track == AUDIO }
        check(v.isNotEmpty()) { "Нет ни одного кадра" }
        val tracks = ArrayList<ByteArray>()
        var longest = 0L
        fun put(e: List<Entry>, cfg: TrackCfg) {
            val (box, ms) = trak(tracks.size + 1, e, all, cfg)
            tracks += box
            longest = maxOf(longest, ms)
        }
        put(v, video)
        if (audio != null && a.isNotEmpty()) put(a, audio)
        val moov = box("moov") {
            full("mvhd", 1) {
                long(0); long(0); int(1000); long(longest)
                int(0x10000); short(0x100); zero(10); matrix(); zero(24); int(tracks.size + 1)
            }
            tracks.forEach { raw(it) }
        }
        ch.truncate(pos)
        writeAll(ByteBuffer.wrap(moov), pos)
        writeAll(ByteBuffer.allocate(8).apply { putLong(pos - 32); flip() }, 40)
        ch.force(true)
    }

    override fun close() {
        index.close()
        ch.close()
    }

    // ---------- оглавление ----------

    private fun trak(id: Int, e: List<Entry>, all: List<Entry>, c: TrackCfg): Pair<ByteArray, Long> {
        val isVideo = c.width > 0
        val scale = if (isVideo) 90000L else c.sampleRate.toLong()
        fun ticks(us: Long) = (us * scale + 500_000) / 1_000_000
        val first = maxOf(0L, e[0].pts)
        val t = LongArray(e.size) { ticks(maxOf(0L, e[it].pts) - first) }
        val delta = IntArray(e.size) { i ->
            if (i + 1 < t.size) (t[i + 1] - t[i]).toInt().coerceAtLeast(0) else 0
        }
        if (delta.size > 1) delta[delta.size - 1] = delta[delta.size - 2]
        else delta[0] = (scale / 25).toInt()
        val dur = delta.sumOf { it.toLong() }
        val durMs = dur * 1000 / scale
        val startMs = first / 1000

        // куски: подряд идущие кадры одной дорожки
        val chunkOff = ArrayList<Long>()
        val chunkLen = ArrayList<Int>()
        var prev = -1
        for (x in all) {
            if (x.track == e[0].track) {
                if (prev == x.track) chunkLen[chunkLen.size - 1]++ else { chunkOff += x.offset; chunkLen += 1 }
            }
            prev = x.track
        }

        val b = box("trak") {
            full("tkhd", 1, 3) {
                long(0); long(0); int(id); int(0); long(startMs + durMs)
                zero(8); short(0); short(if (isVideo) 0 else 1); short(if (isVideo) 0 else 0x100); short(0)
                matrix(); int(c.width shl 16); int(c.height shl 16)
            }
            if (startMs > 0) sub("edts") {
                full("elst", 1) {
                    int(2)
                    long(startMs); long(-1); int(0x10000)
                    long(durMs); long(0); int(0x10000)
                }
            }
            sub("mdia") {
                full("mdhd", 1) { long(0); long(0); int(scale.toInt()); long(dur); short(0x55C4); short(0) }
                full("hdlr") {
                    int(0); str(if (isVideo) "vide" else "soun"); zero(12); str(if (isVideo) "Video" else "Sound"); byte(0)
                }
                sub("minf") {
                    if (isVideo) full("vmhd", 0, 1) { zero(8) } else full("smhd") { zero(4) }
                    sub("dinf") { full("dref") { int(1); full("url ", 0, 1) {} } }
                    sub("stbl") {
                        full("stsd") { int(1); if (isVideo) videoEntry(c) else audioEntry(c) }
                        val runs = runs(delta)
                        full("stts") { int(runs.size); runs.forEach { int(it.second); int(it.first) } }
                        if (isVideo) {
                            val keys = e.indices.filter { e[it].key }
                            full("stss") { int(keys.size); keys.forEach { int(it + 1) } }
                        }
                        full("stsc") {
                            val r = ArrayList<IntArray>()
                            chunkLen.forEachIndexed { i, n -> if (r.isEmpty() || r.last()[1] != n) r += intArrayOf(i + 1, n) }
                            int(r.size); r.forEach { int(it[0]); int(it[1]); int(1) }
                        }
                        full("stsz") { int(0); int(e.size); e.forEach { int(it.size) } }
                        full("co64") { int(chunkOff.size); chunkOff.forEach { long(it) } }
                    }
                }
            }
        }
        return b to startMs + durMs
    }

    private fun runs(d: IntArray): List<Pair<Int, Int>> {
        val r = ArrayList<Pair<Int, Int>>()
        for (x in d) if (r.isNotEmpty() && r.last().first == x) r[r.size - 1] = x to r.last().second + 1 else r += x to 1
        return r
    }

    private fun Box.videoEntry(c: TrackCfg) {
        val hevc = c.mime == "video/hevc"
        sub(if (hevc) "hvc1" else "avc1") {
            zero(6); short(1); zero(16); short(c.width); short(c.height)
            int(0x480000); int(0x480000); int(0); short(1); zero(32); short(24); short(0xFFFF)
            val nals = Nal.split(c.csd)
            if (hevc) sub("hvcC") { raw(Nal.hvcc(nals)) } else sub("avcC") { raw(Nal.avcc(nals)) }
            sub("colr") { str("nclx"); short(1); short(1); short(1); byte(0) }
        }
    }

    private fun Box.audioEntry(c: TrackCfg) = sub("mp4a") {
        zero(6); short(1); zero(8); short(c.channels); short(16); int(0); int(c.sampleRate shl 16)
        full("esds") {
            val asc = c.csd[0]
            byte(3); byte(23 + asc.size); short(1); byte(0)
            byte(4); byte(15 + asc.size); byte(0x40); byte(0x15); zero(3); int(0); int(0)
            byte(5); byte(asc.size); raw(asc)
            byte(6); byte(1); byte(2)
        }
    }

    private class Box {
        val bytes = ByteArrayOutputStream()
        private val o = DataOutputStream(bytes)
        fun byte(v: Int) = o.writeByte(v)
        fun short(v: Int) = o.writeShort(v)
        fun int(v: Int) = o.writeInt(v)
        fun long(v: Long) = o.writeLong(v)
        fun str(s: String) = o.write(s.toByteArray())
        fun raw(b: ByteArray) = o.write(b)
        fun zero(n: Int) = o.write(ByteArray(n))
        fun matrix() = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000).forEach { int(it) }
        fun sub(type: String, f: Box.() -> Unit) {
            val b = Box().apply(f).bytes.toByteArray()
            int(b.size + 8); str(type); raw(b)
        }
        fun full(type: String, ver: Int = 0, flags: Int = 0, f: Box.() -> Unit) = sub(type) { int(ver shl 24 or flags); f() }
    }

    private fun box(type: String, f: Box.() -> Unit) = Box().apply { sub(type, f) }.bytes.toByteArray()
}

/** Разбор H.264/H.265: Android отдаёт кадры со стартовыми кодами, а MP4 хранит их с длинами. */
object Nal {
    fun split(csd: List<ByteArray>) = csd.flatMap { split(it) }

    fun split(b: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 2 < b.size) {
            if (b[i + 2] > 1) i += 3
            else if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts += i + 3; i += 3 }
            else i++
        }
        if (starts.isEmpty()) return listOf(b)
        return starts.mapIndexed { n, s ->
            var e = if (n + 1 < starts.size) starts[n + 1] - 3 else b.size
            while (n + 1 < starts.size && e > s && b[e - 1].toInt() == 0) e--
            b.copyOfRange(s, e)
        }
    }

    /** Стартовые коды → длины. prefix — наборы параметров, которые надо вложить перед кадром. */
    fun toLengths(b: ByteArray, prefix: List<ByteArray> = emptyList()): ByteBuffer {
        val n = prefix + split(b)
        val o = ByteBuffer.allocate(n.sumOf { it.size + 4 })
        n.forEach { o.putInt(it.size).put(it) }
        o.flip()
        return o
    }

    fun avcc(nals: List<ByteArray>): ByteArray {
        val sps = nals.filter { it[0].toInt() and 31 == 7 }
        val pps = nals.filter { it[0].toInt() and 31 == 8 }
        val o = ByteArrayOutputStream()
        val d = DataOutputStream(o)
        d.write(byteArrayOf(1, sps[0][1], sps[0][2], sps[0][3], -1))
        d.writeByte(0xE0 or sps.size)
        sps.forEach { d.writeShort(it.size); d.write(it) }
        d.writeByte(pps.size)
        pps.forEach { d.writeShort(it.size); d.write(it) }
        if (sps[0][1].toInt() and 0xFF in intArrayOf(100, 110, 122, 144)) d.write(byteArrayOf(0xFD.toByte(), 0xF8.toByte(), 0xF8.toByte(), 0))
        return o.toByteArray()
    }

    fun hvcc(nals: List<ByteArray>): ByteArray {
        fun type(n: ByteArray) = n[0].toInt() shr 1 and 63
        val sps = unescape(nals.first { type(it) == 33 })
        val o = ByteArrayOutputStream()
        val d = DataOutputStream(o)
        d.writeByte(1)
        d.write(sps, 3, 12) // профиль, совместимость, ограничения, уровень
        d.writeShort(0xF000); d.writeByte(0xFC)
        d.writeByte(0xFD); d.writeByte(0xF8); d.writeByte(0xF8) // 4:2:0, 8 бит
        d.writeShort(0)
        val layers = (sps[2].toInt() shr 1 and 7) + 1
        d.writeByte(layers shl 3 or ((sps[2].toInt() and 1) shl 2) or 3)
        val groups = listOf(32, 33, 34).map { t -> t to nals.filter { type(it) == t } }.filter { it.second.isNotEmpty() }
        d.writeByte(groups.size)
        for ((t, g) in groups) {
            d.writeByte(0x80 or t); d.writeShort(g.size)
            g.forEach { d.writeShort(it.size); d.write(it) }
        }
        return o.toByteArray()
    }

    private fun unescape(b: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        var z = 0
        for (x in b) {
            if (z >= 2 && x.toInt() == 3) { z = 0; continue }
            z = if (x.toInt() == 0) z + 1 else 0
            o.write(x.toInt())
        }
        return o.toByteArray()
    }
}

/** Звук, подготовленный заранее: подряд «время, размер, данные». */
class AudioFile(file: File) : AutoCloseable {
    private val f = RandomAccessFile(file, "r")
    private val s = java.io.DataInputStream(java.io.BufferedInputStream(java.io.FileInputStream(f.fd), 1 shl 16))
    private var next: Pair<Long, ByteArray>? = null
    init { advance() }

    private fun advance() {
        next = try {
            val pts = s.readLong()
            pts to ByteArray(s.readInt()).also { s.readFully(it) }
        } catch (_: EOFException) { null }
    }

    fun skip(n: Int) = repeat(n) { advance() }

    /** Переписать в MP4 всё, что звучит до указанного времени. */
    fun copyUntil(ptsUs: Long, to: Mp4File) {
        while (true) {
            val n = next ?: return
            if (n.first > ptsUs) return
            to.add(Mp4File.AUDIO, ByteBuffer.wrap(n.second), n.first, true)
            advance()
        }
    }

    override fun close() = f.close()
}
