package com.example.einkdemo.ui.writing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.einkdemo.EInkDemoApp
import com.example.einkdemo.data.preferences.EditorPreferences
import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.data.repository.NotebookRepository
import com.example.einkdemo.data.repository.PageAutoSaver
import com.example.einkdemo.domain.engine.PageEditor
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.domain.model.PageContent
import com.example.einkdemo.domain.model.PageSnapshot
import com.example.einkdemo.domain.model.SaveResult
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.eink.EinkDisplayMode
import com.example.einkdemo.recognition.HandwritingRecognizer
import com.example.einkdemo.recognition.ModelStatus
import com.example.einkdemo.rendering.RenderMode
import com.example.einkdemo.ui.writing.canvas.InkCanvasListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * State holder for the Writing Pad POC screen.
 *
 * The canvas reports only *completed* gestures (stroke finished, strokes erased, selection made);
 * per-point input never reaches the ViewModel, so state updates stay off the pen-rendering path.
 */
class WritingViewModel(
    private val repository: NotebookRepository,
    private val recognizer: HandwritingRecognizer,
    private val preferences: EditorPreferences,
    private val eink: EinkDisplayAdapter,
    private val appScope: CoroutineScope,
) : ViewModel(), InkCanvasListener {

    private val editor = PageEditor()
    @Volatile private var pageVersion = 0L
    private var loadGeneration = 0
    private var recognitionJob: Job? = null
    private var saveStatusJob: Job? = null

    private val _state = MutableStateFlow(WritingUiState(settings = preferences.load()))
    val state: StateFlow<WritingUiState> = _state.asStateFlow()

    private val _events = Channel<WritingEvent>(Channel.BUFFERED)
    val events: Flow<WritingEvent> = _events.receiveAsFlow()

    private val autoSaver = PageAutoSaver(
        scope = appScope,
        save = repository::savePage,
        // Autosave status is deliberately NOT shown while writing: every toolbar text change is
        // an extra E-Ink update competing with the ink. It is published after the pen pauses.
        onSaving = {},
        onSaved = { snapshot, result -> publishSavedWhenIdle(snapshot, result) },
        onError = { _, t ->
            _state.update { it.copy(saveStatus = SaveStatus.Failed(t.message ?: "write failed")) }
            _events.trySend(WritingEvent.Message("Save failed: ${t.message}"))
        },
    )

    init {
        eink.autoFullRefreshEvery = _state.value.settings.autoFullRefreshEvery
        viewModelScope.launch {
            load { repository.openLastOrCreate() }
            refreshModelStatus()
        }
    }

    // ------------------------------------------------------------------ loading & saving

    private suspend fun load(block: suspend () -> PageContent) {
        flushCurrentPage()
        _state.update { it.copy(isLoading = true) }
        val content = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(isLoading = false) }
            _events.send(WritingEvent.Message("Could not open notebook: ${e.message}"))
            return
        }
        editor.reset(content.strokes)
        pageVersion = 0
        autoSaver.markClean(content.page.id, 0)
        loadGeneration++
        _state.update {
            it.copy(
                isLoading = false,
                notebookId = content.notebook.id,
                notebookTitle = content.notebook.title,
                pageId = content.page.id,
                pageKey = "${content.page.id}#$loadGeneration",
                background = content.page.background,
                strokes = editor.strokes,
                canUndo = false,
                canRedo = false,
                selectedStrokeIds = emptySet(),
                saveStatus = SaveStatus.Idle,
                notebooksDialog = null,
            )
        }
        content.loadWarning?.let { _events.send(WritingEvent.Message(it)) }
    }

    private fun publishSavedWhenIdle(snapshot: PageSnapshot, result: SaveResult) {
        val saved = SaveStatus.Saved(System.currentTimeMillis(), result.bytes, result.durationMs)
        viewModelScope.launch {
            saveStatusJob?.cancel()
            saveStatusJob = launch {
                delay(SAVE_STATUS_IDLE_MS)
                _state.update {
                    // Only report "Saved" if nothing changed since this write.
                    if (it.pageId == snapshot.pageId && pageVersion == snapshot.version) it.copy(saveStatus = saved) else it
                }
            }
        }
    }

    private fun snapshot(): PageSnapshot? {
        val s = _state.value
        val nb = s.notebookId ?: return null
        val page = s.pageId ?: return null
        return PageSnapshot(nb, page, pageVersion, editor.strokes)
    }

    private suspend fun flushCurrentPage() {
        snapshot()?.let { autoSaver.flush(it) }
    }

    /** Called from Activity.onStop: persists outstanding changes even if the process dies next. */
    fun flushOnStop() {
        val snap = snapshot() ?: return
        appScope.launch { autoSaver.flush(snap) }
    }

    fun saveNow() {
        val snap = snapshot() ?: return
        viewModelScope.launch {
            val result = autoSaver.flush(snap)
            val msg = if (result != null) {
                "Saved ${result.strokeCount} strokes (${result.bytes / 1024} KB, ${result.durationMs} ms)"
            } else {
                "Already saved (${snap.strokes.size} strokes)"
            }
            _events.send(WritingEvent.Message(msg))
        }
    }

    /** Discards in-memory state and reloads the current notebook from storage. */
    fun reopenFromStorage() {
        val id = _state.value.notebookId ?: return
        viewModelScope.launch {
            load { repository.openNotebook(id) }
            _events.send(WritingEvent.Message("Reopened from storage: ${editor.strokes.size} strokes"))
        }
    }

    private fun onDocumentChanged() {
        pageVersion++
        _state.update {
            it.copy(
                strokes = editor.strokes,
                canUndo = editor.canUndo,
                canRedo = editor.canRedo,
            )
        }
        snapshot()?.let(autoSaver::request)
    }

    // ------------------------------------------------------------------ canvas events

    override fun onStrokeCompleted(stroke: Stroke) {
        editor.addStroke(stroke)
        onDocumentChanged()
    }

    override fun onEraseStarted() = editor.beginErase()

    override fun onEraseHits(ids: List<String>) {
        if (editor.erase(ids)) onDocumentChanged()
    }

    override fun onEraseFinished() {
        editor.endErase()
        _state.update { it.copy(canUndo = editor.canUndo, canRedo = editor.canRedo) }
    }

    override fun onSelectionChanged(ids: Set<String>) {
        _state.update { it.copy(selectedStrokeIds = ids) }
    }

    // ------------------------------------------------------------------ toolbar actions

    fun undo() {
        if (editor.undo()) onDocumentChanged()
    }

    fun redo() {
        if (editor.redo()) onDocumentChanged()
    }

    fun requestClear() = _state.update { it.copy(showClearConfirm = it.strokes.isNotEmpty()) }
    fun dismissClear() = _state.update { it.copy(showClearConfirm = false) }

    fun confirmClear() {
        _state.update { it.copy(showClearConfirm = false, selectedStrokeIds = emptySet()) }
        if (editor.clear()) onDocumentChanged()
    }

    fun requestManualRefresh() {
        _events.trySend(WritingEvent.FullRefresh("manual refresh"))
    }

    fun selectTool(tool: EditorTool) = updateSettings { it.copy(tool = tool) }.also {
        if (tool != EditorTool.LASSO) _state.update { it.copy(selectedStrokeIds = emptySet()) }
    }

    /** Thickness for the active pen-type tool, or eraser size when the eraser is active. */
    fun setThickness(value: Float) = updateSettings { s ->
        val brush = s.tool.brush
        when {
            s.tool == EditorTool.ERASER -> s.copy(eraserRadius = value)
            brush != null -> s.withWidth(brush, value)
            else -> s
        }
    }

    fun setPressureEnabled(enabled: Boolean) = updateSettings { it.copy(pressureEnabled = enabled) }
    fun setFingerDrawing(enabled: Boolean) = updateSettings { it.copy(fingerDrawingEnabled = enabled) }
    fun setRenderMode(mode: RenderMode) = updateSettings { it.copy(renderMode = mode) }
    fun setFastInk(enabled: Boolean) = updateSettings { it.copy(fastInk = enabled) }
    fun setSmallDamage(enabled: Boolean) = updateSettings { it.copy(smallDamage = enabled) }
    /** 0 turns prediction off; otherwise the horizon in ms. */
    fun setPredictionMs(ms: Int) = updateSettings {
        if (ms <= 0) it.copy(motionPrediction = false) else it.copy(motionPrediction = true, predictionMs = ms)
    }
    fun setAutoFullRefreshEvery(n: Int) = updateSettings { it.copy(autoFullRefreshEvery = n.coerceIn(0, 500)) }
    fun toggleDiagnostics() = updateSettings { it.copy(diagnosticsVisible = !it.diagnosticsVisible) }

    private fun updateSettings(change: (EditorSettings) -> EditorSettings) {
        val updated = change(_state.value.settings)
        _state.update { it.copy(settings = updated) }
        eink.autoFullRefreshEvery = updated.autoFullRefreshEvery
        preferences.save(updated)
    }

    fun onReadingUiChanged(reading: Boolean) {
        eink.setDisplayMode(
            if (reading) EinkDisplayMode.READING else EinkDisplayMode.WRITING,
            if (reading) "dialog open" else "canvas focused",
        )
    }

    // ------------------------------------------------------------------ notebooks

    fun showNotebooks() {
        viewModelScope.launch {
            flushCurrentPage()
            val list = repository.listNotebooks()
            _state.update { it.copy(notebooksDialog = NotebooksDialogState(list, it.notebookId)) }
        }
    }

    fun dismissNotebooks() = _state.update { it.copy(notebooksDialog = null) }

    fun openNotebook(id: String) {
        viewModelScope.launch { load { repository.openNotebook(id) } }
    }

    fun newNotebook() {
        viewModelScope.launch { load { repository.createNotebook() } }
    }

    fun renameCurrent(title: String) {
        val id = _state.value.notebookId ?: return
        viewModelScope.launch {
            repository.renameNotebook(id, title)
            _state.update { it.copy(notebookTitle = title.trim().ifEmpty { "Untitled" }) }
            showNotebooks()
        }
    }

    // ------------------------------------------------------------------ recognition

    private suspend fun refreshModelStatus(): ModelStatus {
        val status = recognizer.modelStatus()
        _state.update { it.copy(modelStatus = status) }
        return status
    }

    /** Converts the lasso selection, or the whole page when nothing is selected. */
    fun convertToText() {
        val s = _state.value
        val fromSelection = s.selectedStrokeIds.isNotEmpty()
        val strokes = if (fromSelection) s.strokes.filter { it.id in s.selectedStrokeIds } else s.strokes
        if (strokes.isEmpty()) {
            _events.trySend(WritingEvent.Message("Nothing to convert. Write something or select handwriting first."))
            return
        }
        recognitionJob?.cancel()
        recognitionJob = viewModelScope.launch {
            if (refreshModelStatus() != ModelStatus.Ready) {
                _state.update { it.copy(recognition = RecognitionUiState.NeedsModel(downloading = false)) }
                return@launch
            }
            _state.update { it.copy(recognition = RecognitionUiState.Running(strokes.size, fromSelection)) }
            val next = try {
                val out = recognizer.recognize(strokes)
                if (out.candidates.isEmpty()) RecognitionUiState.Error("No text recognised.")
                else RecognitionUiState.Result(out.candidates, out.durationMs, out.engine, out.strokeCount, fromSelection)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RecognitionUiState.Error(e.message ?: e.javaClass.simpleName)
            }
            _state.update { if (it.recognition is RecognitionUiState.Running) it.copy(recognition = next) else it }
        }
    }

    fun downloadModel() {
        viewModelScope.launch {
            _state.update {
                it.copy(modelStatus = ModelStatus.Downloading, recognition = RecognitionUiState.NeedsModel(downloading = true))
            }
            try {
                recognizer.downloadModel()
                refreshModelStatus()
                _state.update { it.copy(recognition = RecognitionUiState.Hidden) }
                convertToText()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshModelStatus()
                _state.update {
                    it.copy(recognition = RecognitionUiState.NeedsModel(false, e.message ?: "Download failed"))
                }
            }
        }
    }

    fun dismissRecognition() {
        recognitionJob?.cancel()
        _state.update { it.copy(recognition = RecognitionUiState.Hidden) }
    }

    fun copyRecognizedText(text: String) {
        _events.trySend(WritingEvent.CopyText(text))
    }

    override fun onCleared() {
        flushOnStop()
        super.onCleared()
    }

    companion object {
        private const val SAVE_STATUS_IDLE_MS = 2500L

        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as EInkDemoApp
                val c = app.container
                WritingViewModel(
                    repository = c.notebookRepository,
                    recognizer = c.recognizer,
                    preferences = c.editorPreferences,
                    eink = c.einkAdapter,
                    appScope = c.applicationScope,
                )
            }
        }
    }
}
