package com.vrvideo.app

import android.content.Context
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Нейросеть глубины MiDaS v2.1 small. Считает на видеочипе, а если он не подходит — на процессоре.
 * Живёт в своём потоке: видеочип требует, чтобы запуск и расчёт шли из одного потока.
 */
class DepthNet(context: Context) : AutoCloseable {
    companion object {
        const val SIZE = 256
        private const val TRY = "gpu_try"

        /** Файл нейросети; при первом обращении распаковывается, это около секунды. */
        @Synchronized
        private fun file(c: Context): File {
            val f = File(c.noBackupFilesDir, "depth1.tflite")
            if (!f.exists()) {
                val t = File(c.noBackupFilesDir, "depth1.tmp")
                val size = Weights.unpack(c.assets.open("depth.bin"), t)
                check(t.length() == size && t.renameTo(f)) { "Не удалось распаковать нейросеть: проверьте свободное место" }
            }
            return f
        }
    }

    private val prefs = context.getSharedPreferences("net", Context.MODE_PRIVATE)
    private val thread = Executors.newSingleThreadExecutor()
    private val model = FileInputStream(file(context)).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
    private val input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
    private var gpu: GpuDelegate? = null
    private var tflite: Interpreter? = null
    private var checked = false
    private val result = FloatArray(SIZE * SIZE)

    private val floats = FloatArray(SIZE * SIZE * 3)
    private val table = FloatArray(256) { (it - 115f) / 58f }
    @Volatile private var runs = 0
    @Volatile private var nanos = 0L

    /** Чем считали и как быстро — чтобы понимать, что тормозит. */
    val info: String
        get() = if (runs == 0) "" else "нейросеть ${nanos / runs / 1_000_000} мс, " + if (gpu != null) "видеочип" else "процессор"

    /**
     * Посчитать глубину в фоне, по порядку вызовов.
     * @param rgba кадр 256×256 снизу вверх, как его отдаёт OpenGL; глубина возвращается в том же порядке
     */
    fun submit(rgba: ByteArray, post: DepthPost, cut: Boolean): Future<FloatArray> = thread.submit(Callable {
        fill(rgba)
        val first = tflite == null
        if (first) start()
        val t = System.nanoTime()
        infer()
        if (!first) { nanos += System.nanoTime() - t; runs++ }
        post.apply(result, cut)
    })

    private fun fill(rgba: ByteArray) {
        var o = 0
        for (y in SIZE - 1 downTo 0) {
            var p = y * SIZE * 4
            repeat(SIZE) {
                floats[o++] = table[rgba[p].toInt() and 255]
                floats[o++] = table[rgba[p + 1].toInt() and 255]
                floats[o++] = table[rgba[p + 2].toInt() and 255]
                p += 4
            }
        }
        input.clear()
        input.asFloatBuffer().put(floats)
    }

    private fun start() {
        // Счётчик растёт, если драйвер видеочипа роняет приложение: после двух раз берём процессор
        val tries = prefs.getInt(TRY, 0)
        if (tries < 2) {
            prefs.edit().putInt(TRY, tries + 1).commit()
            try {
                gpu = GpuDelegate(GpuDelegateFactory.Options().setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED))
                tflite = Interpreter(model, Interpreter.Options().addDelegate(gpu))
                return
            } catch (_: Throwable) {
                stop()
            }
        }
        cpu()
    }

    private fun cpu() {
        checked = true
        tflite = Interpreter(model, Interpreter.Options().setNumThreads(4))
    }

    private fun infer() {
        try {
            once()
            if (!checked) {
                check(result.all { it.isFinite() } && result.max() - result.min() > 1e-3f)
                checked = true
                prefs.edit().putInt(TRY, 0).commit()
            }
        } catch (e: Throwable) {
            if (gpu == null) throw e
            stop() // видеочип не справился — дальше только процессор
            prefs.edit().putInt(TRY, 2).commit()
            cpu()
            once()
        }
    }

    private fun once() {
        input.rewind()
        output.clear()
        tflite!!.run(input, output)
        output.rewind()
        val f = output.asFloatBuffer()
        for (y in SIZE - 1 downTo 0) f.get(result, y * SIZE, SIZE)
    }

    private fun stop() {
        tflite?.close(); tflite = null
        gpu?.close(); gpu = null
    }

    override fun close() {
        thread.submit { stop() }
        thread.shutdown()
    }
}
