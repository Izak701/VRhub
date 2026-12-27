package com.vrvideo.app

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.text.Layout as TextLayout
import android.text.StaticLayout
import android.text.TextPaint

/** Рисует субтитры поверх готового кадра, для очков — каждому глазу. */
class Caption(assets: AssetManager) {
    private val program = Program(assets, "caption.frag")
    private var text = ""
    private var forW = 0
    private var tex: Tex? = null

    /**
     * @param w,h настоящий размер кадра одного глаза: по нему выбирается шрифт
     * @param boxes куда рисовать; если кадр сжат, буквы сжимаются вместе с ним
     */
    fun draw(s: String, w: Int, h: Int, boxes: List<Glasses.Box>, fbo: Int = 0) {
        if (s.isEmpty()) return
        if (s != text || w != forW) make(s, w, h)
        val t = tex ?: return
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        for (b in boxes) program.draw(
            fbo, b.w, Math.round(t.h.toFloat() * b.h / h), "uTex" to t, x = b.x, y = b.y + Math.round(b.h * 0.05f)
        )
        glDisable(GL_BLEND)
    }

    private fun make(s: String, w: Int, h: Int) {
        text = s
        forW = w
        tex?.let { glDeleteTextures(1, intArrayOf(it.id), 0) }
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = minOf(w / 26f, h / 14f).coerceAtLeast(12f); isFakeBoldText = true }
        val l = StaticLayout.Builder.obtain(s, 0, s.length, p, (w * 0.9f).toInt()).setAlignment(TextLayout.Alignment.ALIGN_CENTER).build()
        val b = Bitmap.createBitmap(w, l.height + 8, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.translate(w * 0.05f, 4f)
        p.style = Paint.Style.STROKE; p.strokeWidth = p.textSize / 6; p.strokeJoin = Paint.Join.ROUND; p.color = Color.BLACK
        l.draw(c)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        l.draw(c)
        val t = newTex(0, 0)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, b, 0)
        tex = Tex(t.id, b.width, b.height)
        b.recycle()
    }
}
