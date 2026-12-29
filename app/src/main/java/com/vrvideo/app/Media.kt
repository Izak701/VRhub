package com.vrvideo.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlin.math.roundToInt

fun MediaFormat.int(key: String, def: Int = 0): Int = runCatching { if (containsKey(key)) getInteger(key) else def }.getOrDefault(def)
fun MediaFormat.long(key: String, def: Long = 0): Long = runCatching { if (containsKey(key)) getLong(key) else def }.getOrDefault(def)
val MediaFormat.mime: String get() = getString(MediaFormat.KEY_MIME) ?: ""

fun MediaExtractor.find(prefix: String): Int = (0 until trackCount).firstOrNull { getTrackFormat(it).mime.startsWith(prefix) } ?: -1

/** Что известно об исходном видео. w и h — как его видит зритель: с поворотом и пропорциями пикселя. */
class VideoInfo(
    val name: String, val size: Long, val w: Int, val h: Int, val rot: Int,
    val fps: Float, val durUs: Long, val bitrate: Int, val hdr: Boolean, val mime: String
) {
    companion object {
        fun read(c: Context, uri: Uri): VideoInfo {
            var name = uri.lastPathSegment ?: "video"
            var size = 0L
            if (!Source.net(uri)) c.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) { name = it.getString(0) ?: name; size = if (it.isNull(1)) 0 else it.getLong(1) }
            }
            Source.name(c, uri)?.let { name = it }
            val ex = MediaExtractor()
            try {
                ex.source(c, uri)
                val t = ex.find("video/")
                require(t >= 0) { if (Source.net(uri)) "Сайт не даёт открыть это видео напрямую. Скачайте его в Kino и откройте файл" else "В файле нет видео" }
                val f = ex.getTrackFormat(t)
                val rot = (f.int(MediaFormat.KEY_ROTATION) + 360) % 360
                var w = f.int(MediaFormat.KEY_WIDTH).toFloat()
                val h = f.int(MediaFormat.KEY_HEIGHT)
                require(w > 0 && h > 0) { "Не удалось узнать размер видео" }
                val sw = f.int("sar-width")
                val sh = f.int("sar-height")
                if (sw > 0 && sh > 0) w = w * sw / sh
                val dur = maxOf(f.long(MediaFormat.KEY_DURATION), retriever(c, uri) { r ->
                    (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) * 1000
                } ?: 0)
                ex.selectTrack(t)
                val tr = f.int(MediaFormat.KEY_COLOR_TRANSFER)
                val turn = rot == 90 || rot == 270
                val ew = even(w.roundToInt())
                val eh = even(h)
                return VideoInfo(
                    name, size, if (turn) eh else ew, if (turn) ew else eh, rot, fps(ex, f), dur,
                    if (dur > 0 && size > 0) (size * 8_000_000.0 / dur).toLong().coerceAtMost(200_000_000).toInt() else 0,
                    tr == MediaFormat.COLOR_TRANSFER_ST2084 || tr == MediaFormat.COLOR_TRANSFER_HLG, f.mime
                )
            } finally {
                ex.release()
            }
        }

        private fun even(v: Int) = maxOf(2, v and 1.inv())

        /** Частота по времени первых кадров: в MKV её часто нет в описании. */
        private fun fps(ex: MediaExtractor, f: MediaFormat): Float {
            val t = ArrayList<Long>()
            while (t.size < 60 && ex.sampleTime >= 0) { t += ex.sampleTime; ex.advance() }
            t.sort()
            val measured = if (t.size > 5 && t.last() > t[0]) (t.size - 1) * 1_000_000f / (t.last() - t[0]) else 0f
            val told = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                .recoverCatching { f.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f)
            return (if (measured > 1) measured else if (told > 1) told else 30f).coerceIn(1f, 240f)
        }

        fun <T> retriever(c: Context, uri: Uri, f: (MediaMetadataRetriever) -> T): T? {
            val r = MediaMetadataRetriever()
            return try {
                r.source(c, uri)
                f(r)
            } catch (_: Exception) { null } finally { runCatching { r.release() } }
        }

        fun frame(r: MediaMetadataRetriever, us: Long, max: Int): Bitmap? =
            r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, max, max)

        /** Яркость точек 0..255. */
        fun gray(b: Bitmap): IntArray {
            val px = IntArray(b.width * b.height)
            (if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)).getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            return IntArray(px.size) { p -> ((px[p] shr 16 and 255) * 2 + (px[p] shr 8 and 255) * 5 + (px[p] and 255)) shr 3 }
        }

        /** Похоже ли видео на 3D: сначала имя файла, потом картинка. */
        fun detect(c: Context, uri: Uri, r: MediaMetadataRetriever, i: VideoInfo): Detected? {
            runCatching {
                c.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                    Pano.fromMp4(java.io.FileInputStream(fd.fileDescriptor).channel, i.w, i.h)
                }
            }.getOrNull()?.let { return it }
            val n = Scan.N
            val frames = listOf(0.1, 0.25, 0.4, 0.5, 0.6, 0.75, 0.9).mapNotNull { k ->
                val b = frame(r, (i.durUs * k).toLong(), 640) ?: return@mapNotNull null
                val s = Bitmap.createScaledBitmap(b, n, n, true)
                gray(s)
            }
            return Detect.byPicture(frames, ScanNet(c.assets.open("scan.bin")), ScanNet(c.assets.open("squeeze.bin"), 3), i.name, i.w, i.h)
        }
    }
}

/** Кодировщик, который точно тянет нужный размер. */
class EncoderPick(val name: String, val mime: String, val w: Int, val h: Int, val maxBitrate: Int) {
    companion object {
        private val all by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder } }

        fun find(w: Int, h: Int): EncoderPick? {
            // H.264 открывается везде, H.265 — запасной; программные кодировщики — в последнюю очередь
            for (hw in listOf(true, false)) for (mime in listOf("video/avc", "video/hevc")) for (e in all) {
                if (e.isHardwareAccelerated != hw || mime !in e.supportedTypes) continue
                val caps = e.getCapabilitiesForType(mime)
                val v = caps.videoCapabilities ?: continue
                if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
                val aw = maxOf(2, v.widthAlignment)
                val ah = maxOf(2, v.heightAlignment)
                val ow = w / aw * aw
                val oh = h / ah * ah
                if (ow > 0 && oh > 0 && v.isSizeSupported(ow, oh)) return EncoderPick(e.name, mime, ow, oh, v.bitrateRange.upper)
            }
            return null
        }

        /** Размер готового кадра до подгонки под кодировщик. */
        fun outSize(i: VideoInfo, layout: Layout, srcHalf: Boolean): Pair<Int, Int> = when {
            srcHalf || layout == Layout.MONO -> i.w to i.h
            layout == Layout.SBS -> i.w / 2 to i.h
            else -> i.w to i.h / 2
        }

        /** Если размер великоват для телефона, уменьшаем, сохраняя пропорции. */
        fun fit(w: Int, h: Int): EncoderPick? {
            for (k in listOf(1f, 0.75f, 0.5f, 0.375f, 0.25f)) find((w * k).toInt(), (h * k).toInt())?.let { return it }
            return null
        }

        fun bitrate(p: EncoderPick, i: VideoInfo): Int {
            val px = p.w.toDouble() * p.h * i.fps.coerceIn(15f, 60f)
            val wanted = maxOf(px * 0.12, minOf(i.bitrate * 1.3, px * 0.25)) * if (p.mime == "video/hevc") 0.7 else 1.0
            return wanted.toInt().coerceIn(1_500_000, 80_000_000).coerceAtMost(p.maxBitrate)
        }
    }
}
