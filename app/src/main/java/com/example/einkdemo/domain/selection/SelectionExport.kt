package com.example.einkdemo.domain.selection

import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.Stroke

/**
 * Reusable, renderer-independent description of handwriting the student selected.
 *
 * Produced by the Writing Pad for both "Convert to Text" (now) and "Ask AI" (later workstream).
 * Consumers can use the raw strokes, the recognised text, or render an image via
 * [com.example.einkdemo.rendering.StrokeRenderer.renderToBitmap].
 */
data class SelectionExport(
    val notebookId: String,
    val pageId: String,
    /** Strokes in writing order, page coordinates. */
    val strokes: List<Stroke>,
    val bounds: Bounds,
    val recognizedText: String? = null,
)

/**
 * Integration point for the AI Teaching Assistant (section 5 of the spec).
 * Intentionally not implemented in the hardware POC; the AI module will provide it.
 */
interface AiSelectionAdapter {
    suspend fun ask(selection: SelectionExport, studentQuestion: String): String
}

fun buildSelectionExport(
    notebookId: String,
    pageId: String,
    allStrokes: List<Stroke>,
    selectedIds: Set<String>,
    recognizedText: String? = null,
): SelectionExport {
    val strokes = if (selectedIds.isEmpty()) allStrokes else allStrokes.filter { it.id in selectedIds }
    return SelectionExport(
        notebookId = notebookId,
        pageId = pageId,
        strokes = strokes,
        bounds = Bounds.unionOf(strokes.map { it.bounds }),
        recognizedText = recognizedText,
    )
}
