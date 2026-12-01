package com.example.einkdemo.rendering

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.PageSpec

/** Background layer, drawn in page coordinates beneath (and separate from) handwriting. */
class PageBackgroundRenderer {
    private val fill = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE }
    private val line = Paint().apply { color = 0xFFB0B0B0.toInt(); style = Paint.Style.STROKE }

    /** [scale] is page->view scale, used to keep hairlines ~1px regardless of zoom. */
    fun draw(canvas: Canvas, background: PageBackground, scale: Float) {
        val w = PageSpec.WIDTH
        val h = PageSpec.HEIGHT
        canvas.drawRect(0f, 0f, w, h, fill)
        line.strokeWidth = 1f / scale
        when (background) {
            PageBackground.BLANK -> Unit
            PageBackground.RULED -> {
                var y = 160f
                while (y < h - 40f) { canvas.drawLine(60f, y, w - 60f, y, line); y += 60f }
            }
            PageBackground.GRID -> {
                var x = 50f
                while (x < w) { canvas.drawLine(x, 0f, x, h, line); x += 50f }
                var y = 50f
                while (y < h) { canvas.drawLine(0f, y, w, y, line); y += 50f }
            }
            PageBackground.CORNELL -> {
                canvas.drawLine(0f, 200f, w, 200f, line)
                canvas.drawLine(450f, 200f, 450f, h - 400f, line)
                canvas.drawLine(0f, h - 400f, w, h - 400f, line)
            }
        }
        border.strokeWidth = 1.5f / scale
        canvas.drawRect(0f, 0f, w, h, border)
    }
}
