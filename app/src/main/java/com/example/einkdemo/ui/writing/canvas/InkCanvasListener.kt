package com.example.einkdemo.ui.writing.canvas

import android.graphics.Bitmap
import com.example.einkdemo.domain.model.Stroke

/** Events from the canvas to the ViewModel. Only completed gestures cross this boundary. */
interface InkCanvasListener {
    /**
     * Version of the document after the last change reported here; the stroke list later bound
     * to the canvas carries the version it was taken at.
     */
    val documentVersion: Long
    fun onStrokeCompleted(stroke: Stroke)
    fun onEraseStarted()
    /** Each touched stroke id -> what is left of it, in drawing order (empty = removed). */
    fun onErased(replacements: Map<String, List<Stroke>>)
    fun onEraseFinished()
    fun onSelectionChanged(ids: Set<String>)
    /** The selection was moved, resized or rotated: these strokes replace the ones with their ids. */
    fun onStrokesTransformed(updated: List<Stroke>)
}

/**
 * One smoothed segment of the live stroke, in view pixels. Immutable so it can be handed
 * to the front-buffer render thread safely.
 */
data class LiveSegment(
    val sx: Float, val sy: Float,
    val cx: Float, val cy: Float,
    val ex: Float, val ey: Float,
    val width: Float,
    val color: Int,
    val isDot: Boolean,
    val eventUptimeMs: Long,
    val antiAlias: Boolean,
    /**
     * Eraser result for the rect (sx,sy)-(ex,ey): the canvas pixels that changed, transparent
     * elsewhere, drawn on the live layer so erasing shows with front-buffer latency.
     */
    val patch: Bitmap? = null,
)
