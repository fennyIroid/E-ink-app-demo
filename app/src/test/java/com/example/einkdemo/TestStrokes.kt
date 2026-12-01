package com.example.einkdemo

import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokePoints
import com.example.einkdemo.domain.model.StrokeStyle

/** Builds a straight horizontal or arbitrary stroke for tests. */
fun testStroke(
    id: String,
    xs: List<Float>,
    ys: List<Float>,
    width: Float = 4f,
    brush: BrushType = BrushType.PEN,
): Stroke {
    val n = xs.size
    return Stroke(
        id = id,
        brush = brush,
        color = StrokeStyle.defaultColor(brush),
        baseWidth = width,
        usesPressure = true,
        points = StrokePoints(
            size = n,
            x = xs.toFloatArray(),
            y = ys.toFloatArray(),
            pressure = FloatArray(n) { 0.5f + it * 0.01f },
            tilt = FloatArray(n) { 0.1f },
            orientation = FloatArray(n) { -0.2f },
            timeOffsetMs = IntArray(n) { it * 8 },
        ),
        createdAt = 1_700_000_000_000L,
        modifiedAt = 1_700_000_000_500L,
    )
}

fun hLine(id: String, y: Float, x0: Float = 100f, x1: Float = 300f, steps: Int = 10) =
    testStroke(id, List(steps + 1) { x0 + (x1 - x0) * it / steps }, List(steps + 1) { y })
