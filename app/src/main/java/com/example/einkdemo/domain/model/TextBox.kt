package com.example.einkdemo.domain.model

/**
 * Typed text placed on a page (e.g. pasted handwriting-recognition output).
 * Position and size are page units (see [PageSpec]), like stroke coordinates, so a text box keeps
 * its place on any display. [height] is the box the user sized; the rendered text may need more.
 */
data class TextBox(
    val id: String,
    val text: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    /** Font size in page units. */
    val fontSize: Float = DEFAULT_FONT_SIZE,
    val createdAt: Long,
    val modifiedAt: Long = createdAt,
) {
    fun contains(px: Float, py: Float, actualHeight: Float = height): Boolean =
        px >= x && px <= x + width && py >= y && py <= y + maxOf(height, actualHeight)

    companion object {
        const val DEFAULT_FONT_SIZE = 32f
        const val MIN_WIDTH = 120f
        const val MIN_HEIGHT = 60f
        /** Inner padding in page units, shared by the renderer and the size estimate. */
        const val PADDING = 12f

        /** A box sized for [text] at [x],[y], kept inside the page. */
        fun forText(id: String, text: String, x: Float, y: Float, now: Long, fontSize: Float = DEFAULT_FONT_SIZE): TextBox {
            val lines = text.lines()
            val longest = lines.maxOfOrNull { it.length } ?: 0
            // Rough average glyph width; the user can resize afterwards.
            val maxWidth = PageSpec.WIDTH * 0.8f
            val width = (longest * fontSize * 0.55f + 2 * PADDING).coerceIn(MIN_WIDTH * 2, maxWidth)
            val wrappedLines = lines.sumOf { line ->
                val perLine = ((width - 2 * PADDING) / (fontSize * 0.55f)).toInt().coerceAtLeast(1)
                maxOf(1, (line.length + perLine - 1) / perLine)
            }
            val height = (wrappedLines * fontSize * 1.35f + 2 * PADDING).coerceAtLeast(MIN_HEIGHT)
            val left = x.coerceIn(0f, (PageSpec.WIDTH - width).coerceAtLeast(0f))
            val top = y.coerceIn(0f, (PageSpec.HEIGHT - height).coerceAtLeast(0f))
            return TextBox(id, text, left, top, width, height, fontSize, now)
        }
    }
}
