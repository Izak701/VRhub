package com.vrvideo.app

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class Stopped : Exception()

/** Выполняет задание от начала или с места остановки. Весь код — в одном рабочем потоке. */
class Converter(
    private val c: Context,
    private val job: Job,
    private val stop: () -> Boolean,
    private val progress: (phase: String, done: Float, fps: Float) -> Unit
) {
    private val info = VideoInfo.read(c, job.uri)
    private val endUs = if (job.endUs > 0) job.endUs else Long.MAX_VALUE
    private val lengthUs = (minOf(endUs, if (info.durUs > 0) info.durUs else endUs) - job.startUs).coerceAtLeast(1)

    private fun checkStop() { if (stop()) throw Stopped() }

    /** @return адрес готового видео в галерее */
    fun run(): Uri {
        if (!job.audioReady) prepareAudio()
        val (w, h) = when {
            job.toVr -> sourceSize().let { (w, h) -> (if (job.full) w * 2 else w) to h }
            job.proj != Proj.FLAT -> Pano.outSize(info.w, job.layout, job.proj, job.look.fov)
            else -> EncoderPick.outSize(info, job.layout, job.srcHalf).let { (w, h) -> bigger(w, h) }
        }
        val pick = EncoderPick.fit(w, h) ?: error("Телефон не умеет кодировать видео ${w}×$h")
        val bitrate = EncoderPick.bitrate(pick, info)

        if (job.outUri.isNotEmpty() && !exists(Uri.parse(job.outUri))) { // черновик удалили из памяти
            job.outUri = ""
            job.videoReady = false
        }
        val fresh = job.outUri.isEmpty()
        if (fresh) {
            checkSpace(bitrate)
            job.outUri = create().toString()
            job.save()
        }
        val out = Uri.parse(job.outUri)
        val fd = c.contentResolver.openFileDescriptor(out, "rw") ?: error("Нет доступа к готовому файлу")
        Mp4File(ParcelFileDescriptor.AutoCloseOutputStream(fd).channel, job.index).use { mp4 ->
            if (job.videoReady) mp4.openComplete() else video(mp4, pick, bitrate, fresh)
            progress("Сохраняю", 1f, 0f)
            mp4.finish(job.track("video") ?: error("Кодировщик не выдал ни одного кадра"), job.track("audioCfg"))
        }
        c.contentResolver.update(out, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        return out
    }

    /** Размер кадра с учётом улучшения: мелкое видео заодно увеличивается. */
    private fun bigger(w: Int, h: Int): Pair<Int, Int> {
        val k = if (job.enhance) Enhance.scale(w, h) else 1f
        return ((w * k).toInt() and 1.inv()) to ((h * k).toInt() and 1.inv())
    }

    /** Размер, в котором делается 3D. */
    private fun sourceSize() = bigger(info.w, info.h)

    // ---------- файл ----------

    private fun exists(u: Uri) = runCatching { c.contentResolver.openFileDescriptor(u, "r")!!.close() }.isSuccess

    private fun create(): Uri {
        val base = job.name.substringBeforeLast('.').take(100)
        // по этим пометкам VR-плееры сами включают нужный режим
        val tag = (if (job.straighten) "_ровное" else if (!job.toVr) "_2D" else if (job.full) "_3D_Full_SBS" else "_3D_HSBS") + if (job.sample) "_проба" else ""
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$base$tag.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VR Видео")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return c.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: error("Не удалось создать файл в галерее")
    }

    private fun checkSpace(bitrate: Int) {
        val need = (lengthUs / 1e6 * bitrate / 8 * 1.1).toLong() + job.audio.length() + 50_000_000
        @Suppress("DEPRECATION")
        val free = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
        check(free > need) { "Мало места: нужно около %.1f ГБ, свободно %.1f ГБ".format(need / 1e9, free / 1e9) }
    }

    // ---------- видео ----------

    private fun video(mp4: Mp4File, pick: EncoderPick, bitrate: Int, fresh: Boolean) {
        val from = if (fresh) null else mp4.recover()
        if (from == null) { mp4.begin(); job.setTrack("video", null) }
        val resumeUs = from?.first ?: 0L
        val audio = AudioFile(job.audio).also { it.skip(from?.second ?: 0) }

        val ex = MediaExtractor()
        val writer = EncoderOutput(mp4, audio, pick)
        var enc: MediaCodec? = null
        var input: Surface? = null
        var egl: Egl? = null
        var dec: MediaCodec? = null
        var frames: Frames? = null
        var net: DepthNet? = null
        try {
            ex.setDataSource(c, job.uri, null)
            val t = ex.find("video/")
            val f = ex.getTrackFormat(t)
            ex.selectTrack(t)
            ex.seekTo(job.startUs + resumeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            enc = encoder(pick, bitrate, writer)
            input = enc.createInputSurface()
            enc.start()
            egl = Egl(input)
            if (job.toVr && job.ai) net = DepthNet(c)
            val (sw, sh) = if (job.toVr) sourceSize() else info.w to info.h
            // для 3D улучшается исходный кадр, для обычного видео — готовый
            val enhance = when {
                !job.enhance -> null
                job.toVr -> Enhance(c.assets, sw, sh, sw > info.w * 1.25f)
                else -> {
                    val (w, _) = EncoderPick.outSize(info, job.layout, job.srcHalf)
                    Enhance(c.assets, pick.w, pick.h, job.proj == Proj.FLAT && (job.srcHalf || pick.w > w * 1.25f))
                }
            }
            val r = Renderer(c.assets, sw, sh, net, if (job.toVr) enhance else null)
            frames = Frames()
            dec = decoder(f, frames.surface)

            val crop = Renderer.crop(job.layout)
            val proj = job.proj
            val layout = job.layout
            val look = job.look
            val ai = net?.let { AiFrames(r, it, info.fps, pick.w, pick.h, job.strength) }
            val out = egl
            val b = MediaCodec.BufferInfo()
            var inputDone = false
            var decoded = false
            var lastPts = -1L
            var lastWork = System.nanoTime()
            var count = 0
            val began = System.nanoTime()
            fun speed() = count / ((System.nanoTime() - began) / 1e9f)
            val subs = if (job.subs.exists()) Subs.parse(job.subs.readBytes()) else null
            val caption = subs?.let { Caption(c.assets) }
            // для 3D строка нужна каждому глазу; в Half она сжимается вместе с кадром
            val eyes = if (job.toVr) List(2) { Glasses.Box(it * pick.w / 2, 0, pick.w / 2, pick.h) } else listOf(Glasses.Box(0, 0, pick.w, pick.h))
            val eyeW = if (job.toVr && job.full) pick.w / 2 else pick.w
            // сколько ждали каждый этап — чтобы видеть узкое место
            var waitDec = 0L
            var waitEnc = 0L
            var waitNet = 0L
            fun emit(pts: Long) {
                caption?.draw(subs.at(pts + job.startUs), eyeW, pick.h, eyes)
                val t = System.nanoTime()
                out.swap(pts * 1000)
                lastWork = System.nanoTime()
                waitEnc += lastWork - t
                count++
                progress(if (job.toVr) "Делаю 3D" else if (job.straighten) "Делаю ровное видео" else "Делаю обычное видео", (pts.toFloat() / lengthUs).coerceIn(0f, 1f), speed())
            }
            while (!decoded || ai?.queue?.empty == false) {
                checkStop()
                writer.error?.let { throw it }
                while (!inputDone) { // декодер всегда загружен полностью
                    val i = dec.dequeueInputBuffer(0)
                    if (i < 0) break
                    val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                    // B-кадры идут не по порядку: читаем с запасом в секунду за конец отрезка
                    if (n < 0 || (endUs != Long.MAX_VALUE && ex.sampleTime > endUs + 1_000_000)) {
                        dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
                if (!decoded && ai?.queue?.full != true) {
                    val t = System.nanoTime()
                    val o = dec.dequeueOutputBuffer(b, if (ai?.queue?.empty == false) 1_000 else 5_000)
                    if (o < 0) waitDec += System.nanoTime() - t
                    if (o >= 0) {
                        lastWork = System.nanoTime()
                        val pts = b.presentationTimeUs - job.startUs
                        val past = b.presentationTimeUs >= endUs
                        val show = b.size > 0 && pts >= resumeUs && pts > lastPts && !past
                        decoded = past || b.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        dec.releaseOutputBuffer(o, show)
                        if (show) {
                            lastPts = pts
                            frames.await()
                            waitDec += System.nanoTime() - t
                            if (ai != null) ai.add(frames.tex, frames.matrix, info.rot, pts)
                            else {
                                if (job.toVr) {
                                    r.load(frames.tex, frames.matrix, info.rot)
                                    r.makeDepth()
                                    r.drawStereo(0, pick.w, pick.h, job.strength)
                                } else {
                                    val to = enhance?.source?.fbo ?: 0
                                    if (proj != Proj.FLAT) r.panoDirect(frames.tex, frames.matrix, info.rot, layout, proj, look, pick.w, pick.h, fbo = to)
                                    else r.direct(frames.tex, frames.matrix, info.rot, crop, pick.w, pick.h, look.lens, fbo = to)
                                    enhance?.run(0)
                                }
                                emit(pts)
                            }
                        }
                        if (decoded) ai?.queue?.end()
                    } else check(System.nanoTime() - lastWork < 40_000_000_000) { "Декодер завис на этом видео" }
                }
                if (ai != null) while (true) {
                    val t = System.nanoTime()
                    val pts = ai.queue.next(wait = decoded || ai.queue.full)
                    waitNet += System.nanoTime() - t
                    emit(pts ?: break)
                }
            }
            val all = maxOf(1L, System.nanoTime() - began)
            fun part(name: String, t: Long) = "$name ${t * 100 / all}%"
            job.stat = "%.0f к/с".format(speed()) + (net?.info?.let { if (it.isEmpty()) "" else " · $it" } ?: "") +
                "\nОжидание: " + listOfNotNull(part("декодер", waitDec), part("кодировщик", waitEnc), if (ai != null) part("глубина", waitNet) else null).joinToString()
            check(count > 0 || resumeUs > 0) { "Телефон не смог прочитать кадры этого видео" }
            if (count > 0) {
                enc.signalEndOfInputStream()
                while (!writer.done.await(200, TimeUnit.MILLISECONDS)) {
                    checkStop()
                    check(System.nanoTime() - lastWork < 60_000_000_000) { "Кодировщик не завершил работу" }
                }
            }
            writer.error?.let { throw it }
            audio.copyUntil(Long.MAX_VALUE, mp4)
            job.videoReady = true
            job.save()
        } finally {
            writer.closed = true
            runCatching { dec?.stop() }
            runCatching { dec?.release() }
            runCatching { enc?.stop() }
            runCatching { enc?.release() }
            writer.quit()
            frames?.release()
            egl?.release()
            input?.release()
            net?.close()
            ex.release()
            audio.close()
        }
    }

    private fun decoder(f: MediaFormat, s: Surface): MediaCodec {
        val mime = f.mime
        val rate = f.int(MediaFormat.KEY_FRAME_RATE)
        // поиск декодера не терпит частоту кадров в формате
        val probe = MediaFormat.createVideoFormat(mime, f.int(MediaFormat.KEY_WIDTH), f.int(MediaFormat.KEY_HEIGHT))
        val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(probe)
        val d = try {
            if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(mime)
        } catch (_: Exception) {
            error("Телефон не умеет декодировать это видео (${mime.substringAfter('/')})")
        }
        f.setInteger(MediaFormat.KEY_ROTATION, 0) // поворачиваем сами
        if (rate <= 0) f.setInteger(MediaFormat.KEY_FRAME_RATE, info.fps.toInt().coerceAtLeast(1))
        if (info.hdr && Build.VERSION.SDK_INT >= 31) {
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        try {
            // без этого декодер работает в темпе обычного просмотра
            f.setInteger(MediaFormat.KEY_PRIORITY, 1)
            f.setInteger(MediaFormat.KEY_OPERATING_RATE, 1000)
            try {
                d.configure(f, s, null, 0)
            } catch (_: Exception) { // не каждый декодер принимает запрос скорости
                d.reset()
                f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.round(info.fps))
                d.configure(f, s, null, 0)
            }
            d.start()
        } catch (e: Exception) {
            d.release()
            throw IllegalStateException("Телефон не смог открыть это видео (${mime.substringAfter('/')})", e)
        }
        return d
    }

    private fun encoder(p: EncoderPick, bitrate: Int, out: EncoderOutput): MediaCodec {
        fun format(extra: Boolean) = MediaFormat.createVideoFormat(p.mime, p.w, p.h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, info.fps.let { Math.round(it) }.coerceAtLeast(1))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) // после сбоя теряем не больше ~2 секунд
            if (extra) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PRIORITY, 1)
                // без этого кодировщик работает на частоте обычной съёмки; больше 1000 Snapdragon 8 Gen 2 не принимает
                setInteger(MediaFormat.KEY_OPERATING_RATE, 1000)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
        var last: Exception? = null
        for (extra in listOf(true, false)) {
            val e = MediaCodec.createByCodecName(p.name)
            try {
                e.setCallback(out, out.handler)
                e.configure(format(extra), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return e
            } catch (x: Exception) {
                e.release()
                last = x
            }
        }
        throw IllegalStateException("Кодировщик не принял размер ${p.w}×${p.h}", last)
    }

    /** Кадры декодера как текстура OpenGL. */
    private class Frames {
        private val thread = HandlerThread("frames").apply { start() }
        private val ready = Semaphore(0)
        val tex = oesTex()
        val matrix = FloatArray(16)
        private val st = SurfaceTexture(tex.id).apply { setOnFrameAvailableListener({ ready.release() }, Handler(thread.looper)) }
        val surface = Surface(st)

        fun await() {
            check(ready.tryAcquire(5, TimeUnit.SECONDS)) { "Кадр не пришёл от декодера" }
            st.updateTexImage()
            st.getTransformMatrix(matrix)
        }

        fun release() {
            surface.release()
            st.release()
            thread.quitSafely()
        }
    }

    /** Принимает готовые кадры кодировщика и сразу пишет их в файл вместе со звуком. */
    private inner class EncoderOutput(val mp4: Mp4File, val audio: AudioFile, val pick: EncoderPick) : MediaCodec.Callback() {
        private val thread = HandlerThread("encoder").apply { start() }
        val handler = Handler(thread.looper)
        val done = CountDownLatch(1)
        @Volatile var error: Exception? = null
        @Volatile var closed = false
        private var prefix = emptyList<ByteArray>()

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = guard {
            val csd = listOf("csd-0", "csd-1").mapNotNull { k -> format.getByteBuffer(k)?.let { ByteArray(it.remaining()).also(it::get) } }
            val old = job.track("video")
            if (old == null) {
                job.setTrack("video", TrackCfg(pick.mime, csd, pick.w, pick.h))
                job.save()
            } else if (old.csd.size != csd.size || !old.csd.zip(csd).all { (a, b) -> a.contentEquals(b) }) {
                prefix = Nal.split(csd) // после продолжения параметры другие — кладём их прямо в поток
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val b = codec.getOutputBuffer(index)!!
                b.position(info.offset).limit(info.offset + info.size)
                val a = ByteArray(info.size).also { b.get(it) }
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (key) audio.copyUntil(info.presentationTimeUs, mp4)
                mp4.add(Mp4File.VIDEO, Nal.toLengths(a, if (key) prefix else emptyList()), info.presentationTimeUs, key)
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (error == null) error = IllegalStateException("Ошибка кодировщика: ${e.diagnosticInfo}", e)
            done.countDown()
        }

        private fun guard(f: () -> Unit) {
            if (closed || error != null) return
            try { f() } catch (e: Exception) { if (!closed) { error = e; done.countDown() } }
        }

        fun quit() {
            thread.quitSafely()
            thread.join(3000)
        }
    }

    // ---------- звук ----------

    private fun prepareAudio() {
        progress("Готовлю звук", 0f, 0f)
        job.setTrack("audioCfg", null)
        job.j.remove("noSound")
        DataOutputStream(BufferedOutputStream(FileOutputStream(job.audio), 1 shl 16)).use { o ->
            val ex = MediaExtractor()
            try {
                ex.setDataSource(c, job.uri, null)
                val t = ex.find("audio/")
                if (t >= 0) {
                    val f = ex.getTrackFormat(t)
                    ex.selectTrack(t)
                    ex.seekTo(job.startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    val csd = f.getByteBuffer("csd-0")
                    if (f.mime == "audio/mp4a-latm" && csd != null && csd.remaining() in 2..64 && f.int("is-adts") == 0) copyAudio(ex, f, csd, o)
                    else try { transcode(ex, f, o) } catch (e: Stopped) { throw e } catch (e: Exception) {
                        // Без звука лучше, чем никак; об этом скажем в конце
                        job.j.put("noSound", f.mime.substringAfter('/'))
                        job.setTrack("audioCfg", null)
                    }
                } else if (hasHiddenAudio()) job.j.put("noSound", "неизвестный формат")
            } finally {
                ex.release()
            }
        }
        if (job.track("audioCfg") == null) FileOutputStream(job.audio).close()
        job.audioReady = true
        job.save()
    }

    /** Звук есть, но система его не показала (бывает с DTS). */
    private fun hasHiddenAudio() = VideoInfo.retriever(c, job.uri) {
        it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
    } == true

    private fun DataOutputStream.sample(pts: Long, b: ByteBuffer, n: Int) {
        val a = ByteArray(n)
        b.get(a)
        writeLong(pts); writeInt(n); write(a)
    }

    private fun copyAudio(ex: MediaExtractor, f: MediaFormat, csd: ByteBuffer, o: DataOutputStream) {
        val buf = ByteBuffer.allocateDirect(maxOf(f.int(MediaFormat.KEY_MAX_INPUT_SIZE), 1 shl 17))
        while (true) {
            checkStop()
            buf.clear()
            val n = ex.readSampleData(buf, 0)
            val at = ex.sampleTime
            if (n < 0 || at >= endUs) break
            if (at >= job.startUs) { buf.position(0).limit(n); o.sample(at - job.startUs, buf, n) }
            if (job.startUs == 0L && info.durUs > 0) progress("Готовлю звук", at.toFloat() / info.durUs, 0f)
            ex.advance()
        }
        val a = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
        job.setTrack("audioCfg", TrackCfg("audio/mp4a-latm", listOf(a), sampleRate = f.int(MediaFormat.KEY_SAMPLE_RATE), channels = f.int(MediaFormat.KEY_CHANNEL_COUNT)))
    }

    /** Любой другой звук (AC3, MP3, Opus, FLAC…) → AAC стерео. */
    private fun transcode(ex: MediaExtractor, f: MediaFormat, o: DataOutputStream) {
        val dec = MediaCodec.createDecoderByType(f.mime)
        var enc: MediaCodec? = null
        try {
            dec.configure(f, null, null, 0)
            dec.start()
            val b = MediaCodec.BufferInfo()
            var inDone = false
            var decDone = false
            var encDone = false
            var rate = 0; var ch = 0; var step = 1; var float = false
            var pcm = ShortArray(0) // ждёт кодировщика, стерео
            var pcmPos = 0
            var pcmPts = 0L
            var idle = System.nanoTime()
            fun setup(of: MediaFormat) {
                val r = of.int(MediaFormat.KEY_SAMPLE_RATE)
                ch = of.int(MediaFormat.KEY_CHANNEL_COUNT)
                float = of.int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_FLOAT
                step = (r + 47_999) / 48_000 // 96 и 192 кГц делим нацело
                if (enc != null) { check(r / step == rate) { "Частота звука меняется по ходу файла" }; return }
                rate = r / step
                enc = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                    configure(MediaFormat.createAudioFormat("audio/mp4a-latm", rate, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                    }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }
            while (!encDone) {
                checkStop()
                check(System.nanoTime() - idle < 30_000_000_000) { "Декодер звука завис" }
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(2_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime >= endUs) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                if (!decDone && pcmPos >= pcm.size) {
                    val i = dec.dequeueOutputBuffer(b, 2_000)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) setup(dec.outputFormat)
                    else if (i >= 0) {
                        idle = System.nanoTime()
                        if (b.size > 0 && b.presentationTimeUs >= job.startUs) {
                            if (enc == null) setup(dec.outputFormat)
                            val d = dec.getOutputBuffer(i)!!
                            d.position(b.offset).limit(b.offset + b.size)
                            pcm = stereo(d.slice().order(ByteOrder.nativeOrder()), ch, float, step)
                            pcmPos = 0
                            pcmPts = b.presentationTimeUs - job.startUs
                            if (info.durUs > 0) progress("Готовлю звук", (pcmPts.toFloat() / lengthUs).coerceIn(0f, 1f), 0f)
                        }
                        dec.releaseOutputBuffer(i, false)
                        if (b.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decDone = true
                    }
                }
                val e = enc
                if (e == null) { check(!decDone) { "Пустая звуковая дорожка" }; continue }
                if (pcmPos < pcm.size || (decDone && pcmPos >= 0)) {
                    val i = e.dequeueInputBuffer(2_000)
                    if (i >= 0) {
                        val s = e.getInputBuffer(i)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val n = minOf(s.capacity() and 1.inv(), pcm.size - pcmPos)
                        val at = pcmPts + pcmPos / 2 * 1_000_000L / rate
                        if (n > 0) {
                            s.put(pcm, pcmPos, n)
                            e.queueInputBuffer(i, 0, n * 2, at, 0)
                            pcmPos += n
                        } else {
                            e.queueInputBuffer(i, 0, 0, at, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            pcm = ShortArray(0)
                            pcmPos = -1 // конец отправлен один раз
                        }
                    }
                }
                while (true) {
                    val i = e.dequeueOutputBuffer(b, if (pcmPos < 0) 5_000 else 0)
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val csd = e.outputFormat.getByteBuffer("csd-0")!!
                        job.setTrack("audioCfg", TrackCfg("audio/mp4a-latm", listOf(ByteArray(csd.remaining()).also { csd.get(it) }), sampleRate = rate, channels = 2))
                    } else if (i >= 0) {
                        idle = System.nanoTime()
                        if (b.size > 0 && b.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val d = e.getOutputBuffer(i)!!
                            d.position(b.offset).limit(b.offset + b.size)
                            o.sample(maxOf(0, b.presentationTimeUs), d, b.size)
                        }
                        e.releaseOutputBuffer(i, false)
                        if (b.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { encDone = true; break }
                    } else break
                }
            }
        } finally {
            runCatching { dec.release() }
            runCatching { enc?.release() }
        }
    }
}

/** Свести любое число каналов в стерео; step — во сколько раз уменьшить частоту. */
fun stereo(b: ByteBuffer, ch: Int, float: Boolean, step: Int): ShortArray {
    val fb = if (float) b.asFloatBuffer() else null
    val sb = if (float) null else b.asShortBuffer()
    val total = (fb?.remaining() ?: sb!!.remaining()) / ch
    fun at(frame: Int, c: Int): Float = fb?.get(frame * ch + c) ?: (sb!!.get(frame * ch + c) / 32768f)
    val out = ShortArray(total / step * 2)
    for (i in 0 until total / step) {
        var l = 0f
        var r = 0f
        for (k in 0 until step) {
            val f = i * step + k
            when {
                ch == 1 -> { l += at(f, 0); r += at(f, 0) }
                ch < 6 -> { l += at(f, 0); r += at(f, 1) }
                else -> { // 5.1: Л, П, центр, сабвуфер, тылы — голос из центра обязателен
                    val mid = at(f, 2) * 0.707f
                    l += (at(f, 0) + mid + at(f, 4) * 0.5f) * 0.6f
                    r += (at(f, 1) + mid + at(f, 5) * 0.5f) * 0.6f
                }
            }
        }
        out[i * 2] = (l / step * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        out[i * 2 + 1] = (r / step * 32767f).toInt().coerceIn(-32768, 32767).toShort()
    }
    return out
}
