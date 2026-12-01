package com.example.einkdemo.ui.writing.canvas

import com.example.einkdemo.domain.model.Stroke

/** Events from the canvas to the ViewModel. Only completed gestures cross this boundary. */
interface InkCanvasListener {
    fun onStrokeCompleted(stroke: Stroke)
    fun onEraseStarted()
    fun onEraseHits(ids: List<String>)
    fun onEraseFinished()
    fun onSelectionChanged(ids: Set<String>)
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
)
