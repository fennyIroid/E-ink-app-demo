package com.example.einkdemo.data.preferences

import android.content.Context
import androidx.core.content.edit
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.rendering.RenderMode

/** Tool and developer settings, restored when the app is reopened. Widths are page units. */
data class EditorSettings(
    val tool: EditorTool = EditorTool.PEN,
    val penWidth: Float = 3.5f,
    val pencilWidth: Float = 2.5f,
    val highlighterWidth: Float = 18f,
    val eraserRadius: Float = 14f,
    val pressureEnabled: Boolean = true,
    /** Off by default: only the EMR pen writes, fingers and palms never do. */
    val fingerDrawingEnabled: Boolean = false,
    /** Front-buffered live ink: lowest measured latency on the AiPaper Pro. */
    val renderMode: RenderMode = RenderMode.FRONT_BUFFERED,
    /** Automatic anti-ghosting full refresh after this many partial updates (0 = off). */
    val autoFullRefreshEvery: Int = 40,
    val diagnosticsVisible: Boolean = false,
    /**
     * Render ink as pure black/white pixels (no anti-aliasing). E-Ink pipelines can update
     * 1-bit content with fast waveforms; grey edge pixels force slower greyscale updates.
     */
    val fastInk: Boolean = true,
    /** Draw a predicted tail ahead of the pen to hide part of the display latency. */
    val motionPrediction: Boolean = true,
    /** How far ahead the predicted tail reaches, in ms of pen travel. */
    val predictionMs: Int = 24,
    /** Send only the changed area of each front-buffer frame to the compositor (diagnostics A/B). */
    val smallDamage: Boolean = true,
) {
    fun widthFor(brush: BrushType): Float = when (brush) {
        BrushType.PEN -> penWidth
        BrushType.PENCIL -> pencilWidth
        BrushType.HIGHLIGHTER -> highlighterWidth
    }

    fun withWidth(brush: BrushType, width: Float): EditorSettings = when (brush) {
        BrushType.PEN -> copy(penWidth = width)
        BrushType.PENCIL -> copy(pencilWidth = width)
        BrushType.HIGHLIGHTER -> copy(highlighterWidth = width)
    }
}

class EditorPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("editor_settings", Context.MODE_PRIVATE)

    fun load(): EditorSettings {
        val d = EditorSettings()
        return EditorSettings(
            tool = enumOr(prefs.getString(KEY_TOOL, null), d.tool),
            penWidth = prefs.getFloat(KEY_PEN, d.penWidth),
            pencilWidth = prefs.getFloat(KEY_PENCIL, d.pencilWidth),
            highlighterWidth = prefs.getFloat(KEY_HIGHLIGHTER, d.highlighterWidth),
            eraserRadius = prefs.getFloat(KEY_ERASER, d.eraserRadius),
            pressureEnabled = prefs.getBoolean(KEY_PRESSURE, d.pressureEnabled),
            fingerDrawingEnabled = prefs.getBoolean(KEY_FINGER, d.fingerDrawingEnabled),
            renderMode = enumOr(prefs.getString(KEY_RENDER, null), d.renderMode),
            autoFullRefreshEvery = prefs.getInt(KEY_AUTO_REFRESH, d.autoFullRefreshEvery),
            diagnosticsVisible = prefs.getBoolean(KEY_DIAG, d.diagnosticsVisible),
            fastInk = prefs.getBoolean(KEY_FAST_INK, d.fastInk),
            motionPrediction = prefs.getBoolean(KEY_PREDICTION, d.motionPrediction),
            predictionMs = prefs.getInt(KEY_PREDICTION_MS, d.predictionMs),
            smallDamage = prefs.getBoolean(KEY_SMALL_DAMAGE, d.smallDamage),
        )
    }

    fun save(s: EditorSettings) = prefs.edit {
        putString(KEY_TOOL, s.tool.name)
        putFloat(KEY_PEN, s.penWidth)
        putFloat(KEY_PENCIL, s.pencilWidth)
        putFloat(KEY_HIGHLIGHTER, s.highlighterWidth)
        putFloat(KEY_ERASER, s.eraserRadius)
        putBoolean(KEY_PRESSURE, s.pressureEnabled)
        putBoolean(KEY_FINGER, s.fingerDrawingEnabled)
        putString(KEY_RENDER, s.renderMode.name)
        putInt(KEY_AUTO_REFRESH, s.autoFullRefreshEvery)
        putBoolean(KEY_DIAG, s.diagnosticsVisible)
        putBoolean(KEY_FAST_INK, s.fastInk)
        putBoolean(KEY_PREDICTION, s.motionPrediction)
        putInt(KEY_PREDICTION_MS, s.predictionMs)
        putBoolean(KEY_SMALL_DAMAGE, s.smallDamage)
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
        name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

    private companion object {
        const val KEY_TOOL = "tool"
        const val KEY_PEN = "pen_width"
        const val KEY_PENCIL = "pencil_width"
        const val KEY_HIGHLIGHTER = "highlighter_width"
        const val KEY_ERASER = "eraser_radius"
        const val KEY_PRESSURE = "pressure"
        const val KEY_FINGER = "finger_drawing"
        const val KEY_RENDER = "render_mode"
        const val KEY_AUTO_REFRESH = "auto_full_refresh_every"
        const val KEY_DIAG = "diagnostics"
        const val KEY_FAST_INK = "fast_ink"
        const val KEY_PREDICTION = "motion_prediction"
        const val KEY_PREDICTION_MS = "prediction_ms"
        const val KEY_SMALL_DAMAGE = "small_damage"
    }
}
