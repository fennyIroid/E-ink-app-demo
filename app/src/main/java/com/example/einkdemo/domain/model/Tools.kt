package com.example.einkdemo.domain.model

/** Brush used to create a stroke. Persisted by [storageKey], so never rename keys. */
enum class BrushType(val storageKey: String) {
    PEN("pen"),
    PENCIL("pencil"),
    HIGHLIGHTER("highlighter");

    companion object {
        fun fromKey(key: String): BrushType = entries.firstOrNull { it.storageKey == key } ?: PEN
    }
}

/** Tool currently selected in the toolbar. */
enum class EditorTool(val label: String, val brush: BrushType?) {
    PEN("Pen", BrushType.PEN),
    PENCIL("Pencil", BrushType.PENCIL),
    HIGHLIGHTER("Marker", BrushType.HIGHLIGHTER),
    ERASER("Eraser", null),
    LASSO("Select", null),
    /** Tap the page to type a new text box, or tap an existing one to edit it. */
    TEXT("Text", null);

    val isDrawingTool: Boolean get() = brush != null
}

/** Notebook page template. Rendered as a separate layer underneath the handwriting. */
enum class PageBackground(val storageKey: String) {
    BLANK("blank"),
    RULED("ruled"),
    GRID("grid"),
    CORNELL("cornell");

    companion object {
        fun fromKey(key: String?): PageBackground = entries.firstOrNull { it.storageKey == key } ?: BLANK
    }
}

/**
 * Resolution-independent page coordinate system. All stroke data is stored in these units;
 * the viewport maps them onto whatever physical display / orientation is in use.
 * 3:4 matches the 1920 x 2560 panel.
 */
object PageSpec {
    const val WIDTH = 1500f
    const val HEIGHT = 2000f
}
