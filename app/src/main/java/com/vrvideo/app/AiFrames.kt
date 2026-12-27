package com.vrvideo.app

import android.opengl.GLES30.*
import java.nio.ByteBuffer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Чтение маленького кадра из видеопамяти без остановки видеочипа. */
class Readback(private val n: Int) {
    private val pbo = IntArray(1).also {
        glGenBuffers(1, it, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, it[0])
        glBufferData(GL_PIXEL_PACK_BUFFER, n * n * 4, null, GL_STREAM_READ)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
    }[0]
    private var fence = 0L

    fun start(from: Target) {
        glBindFramebuffer(GL_FRAMEBUFFER, from.fbo)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo)
        glReadPixels(0, 0, n, n, GL_RGBA, GL_UNSIGNED_BYTE, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        glFlush()
    }

    /** null — видеочип ещё не закончил (только при wait = false). */
    fun get(wait: Boolean): ByteArray? {
        val x = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, if (wait) 5_000_000_000 else 0)
        if (x == GL_TIMEOUT_EXPIRED && !wait) return null
        check(x == GL_ALREADY_SIGNALED || x == GL_CONDITION_SATISFIED) { "Видеочип не отвечает" }
        glDeleteSync(fence)
        val a = ByteArray(n * n * 4)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo)
        (glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, a.size, GL_MAP_READ_BIT) as ByteBuffer).get(a)
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        return a
    }
}

/** Кадр, который ждёт глубину: полный размер и уменьшенная копия. */
class Slot(val src: Target, var small: Target, val read: Readback)

/** Опорный кадр: уменьшенная копия и её глубина. */
class DepthKey(var small: Target, val tex: Tex) { var job: Future<FloatArray>? = null }

/** Связывает [DepthQueue] с OpenGL и нейросетью. */
class AiFrames(
    private val r: Renderer, private val net: DepthNet, fps: Float,
    private val w: Int, private val h: Int, private val strength: Int
) : DepthQueue.Io<Slot, DepthKey> {
    private val n = DepthNet.SIZE
    // не реже 8 опорных кадров в секунду; для кадров больше Full HD очередь короче — она вся в видеопамяти
    val queue = DepthQueue(Math.round(fps / 8).coerceIn(3, if (r.srcW.toLong() * r.srcH > 2_300_000) 3 else 5), this)
    private val post = DepthPost(n * n)
    private val cuts = SceneCut()
    private val slots = ArrayList<Slot>()
    private val keys = ArrayList<DepthKey>()
    private val jobs = ArrayList<Future<FloatArray>>()

    fun add(oes: Tex, st: FloatArray, rot: Int, pts: Long) {
        val s = slots.removeLastOrNull() ?: Slot(newTarget(r.srcW, r.srcH), newTarget(n, n), Readback(n))
        r.load(oes, st, rot, s.src)
        r.shrink(s.src.tex, s.small)
        s.read.start(s.small)
        queue.add(s, pts)
    }

    override fun pixels(s: Slot, wait: Boolean) = s.read.get(wait)

    override fun isCut(px: ByteArray) = cuts.isCut(luma(px, n))

    override fun key(s: Slot, px: ByteArray, cut: Boolean): DepthKey {
        val k = keys.removeLastOrNull() ?: DepthKey(newTarget(n, n), newTex(n, n, GL_R16F))
        val t = k.small; k.small = s.small; s.small = t // уменьшенная копия уходит к опорному без копирования
        k.job = net.submit(px, post, cut).also { jobs += it }
        return k
    }

    override fun ready(k: DepthKey, wait: Boolean): Boolean {
        val j = k.job ?: return true
        if (!wait && !j.isDone) return false
        r.upload(k.tex, try { j.get(60, TimeUnit.SECONDS) } catch (e: ExecutionException) { throw e.cause ?: e })
        k.job = null
        return true
    }

    override fun draw(s: Slot, a: DepthKey, b: DepthKey?, mix: Float) {
        val d = r.refine(s.src.tex, a.small.tex, a.tex, (b ?: a).small.tex, (b ?: a).tex, if (b == null) 0f else mix)
        r.drawStereo(0, w, h, strength, s.src.tex, d)
    }

    override fun free(s: Slot) { slots += s }
    override fun drop(k: DepthKey) { keys += k }
    override fun backlog() = jobs.count { !it.isDone }.also { jobs.removeAll { j -> j.isDone } }
}
