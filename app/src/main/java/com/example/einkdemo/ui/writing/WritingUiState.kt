package com.example.einkdemo.ui.writing

import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.domain.model.NotebookSummary
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.TextBox
import com.example.einkdemo.recognition.ModelStatus
import com.example.einkdemo.recognition.RecognitionCandidate

data class WritingUiState(
    val isLoading: Boolean = true,
    val notebookId: String? = null,
    val notebookTitle: String = "",
    val pageId: String? = null,
    /** Changes whenever a page is (re)opened, forcing a full canvas rebuild + full refresh. */
    val pageKey: String = "",
    val background: PageBackground = PageBackground.BLANK,
    val strokes: List<Stroke> = emptyList(),
    /** Document version of [strokes]; lets the canvas ignore a list it has already moved past. */
    val strokesVersion: Long = 0,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val settings: EditorSettings = EditorSettings(),
    val selectedStrokeIds: Set<String> = emptySet(),
    /** Ink copied or cut from a selection, ready to paste with a long press. */
    val hasInkClipboard: Boolean = false,
    val textBoxes: List<TextBox> = emptyList(),
    /** Text box showing its frame, handles and action bar (null = none). */
    val selectedTextId: String? = null,
    /**
     * New box from the Text tool, not yet part of the page: it is added (one undo step) when it
     * gets text, and dropped if it is left empty.
     */
    val draftTextBox: TextBox? = null,
    val saveStatus: SaveStatus = SaveStatus.Idle,
    val showClearConfirm: Boolean = false,
    val notebooksDialog: NotebooksDialogState? = null,
    val recognition: RecognitionUiState = RecognitionUiState.Hidden,
    val modelStatus: ModelStatus = ModelStatus.Unknown,
) {
    val isReadingUi: Boolean
        get() = showClearConfirm || notebooksDialog != null || recognition != RecognitionUiState.Hidden
}

sealed interface SaveStatus {
    data object Idle : SaveStatus
    data object Unsaved : SaveStatus
    data object Saving : SaveStatus
    data class Saved(val atMillis: Long, val bytes: Long, val durationMs: Long) : SaveStatus
    data class Failed(val message: String) : SaveStatus
}

data class NotebooksDialogState(
    val notebooks: List<NotebookSummary>,
    val currentId: String?,
)

sealed interface RecognitionUiState {
    data object Hidden : RecognitionUiState
    data class NeedsModel(val downloading: Boolean, val error: String? = null) : RecognitionUiState
    data class Running(val strokeCount: Int, val fromSelection: Boolean) : RecognitionUiState
    data class Result(
        val candidates: List<RecognitionCandidate>,
        val durationMs: Long,
        val engine: String,
        val strokeCount: Int,
        val fromSelection: Boolean,
    ) : RecognitionUiState
    data class Error(val message: String) : RecognitionUiState
}

sealed interface WritingEvent {
    data class FullRefresh(val reason: String) : WritingEvent
    data class Message(val text: String) : WritingEvent
    data class CopyText(val text: String) : WritingEvent
}
