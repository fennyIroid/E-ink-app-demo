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
import com.example.einkdemo.domain.engine.Affine
import com.example.einkdemo.domain.engine.PageEditor
import com.example.einkdemo.domain.engine.StrokeTransform
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.domain.model.PageContent
import com.example.einkdemo.domain.model.PageSnapshot
import com.example.einkdemo.domain.model.SaveResult
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.TextBox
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
import java.util.UUID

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
    /** Strokes from the last Copy/Cut of a selection (kept across pages). */
    private var inkClipboard: List<Stroke> = emptyList()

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
        editor.reset(content.strokes, content.textBoxes)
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
                strokesVersion = 0,
                canUndo = false,
                canRedo = false,
                selectedStrokeIds = emptySet(),
                textBoxes = editor.textBoxes,
                selectedTextId = null,
                draftTextBox = null,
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
        return PageSnapshot(nb, page, pageVersion, editor.strokes, editor.textBoxes)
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
                strokesVersion = pageVersion,
                textBoxes = editor.textBoxes,
                // Undo/redo can take away selected ink or the selected box.
                selectedStrokeIds = if (it.selectedStrokeIds.isEmpty()) it.selectedStrokeIds else {
                    val alive = editor.strokes.mapTo(HashSet()) { s -> s.id }
                    it.selectedStrokeIds.filterTo(LinkedHashSet()) { id -> id in alive }
                },
                selectedTextId = it.selectedTextId?.takeIf { id ->
                    editor.textBoxes.any { b -> b.id == id } || it.draftTextBox?.id == id
                },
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

    override val documentVersion: Long get() = pageVersion

    override fun onEraseStarted() = editor.beginErase()

    override fun onErased(replacements: Map<String, List<Stroke>>) {
        if (editor.applyErase(replacements)) onDocumentChanged()
    }

    override fun onEraseFinished() {
        editor.endErase()
        _state.update { it.copy(canUndo = editor.canUndo, canRedo = editor.canRedo) }
    }

    override fun onSelectionChanged(ids: Set<String>) {
        // One selection at a time: ink or a text box.
        _state.update { it.copy(selectedStrokeIds = ids, selectedTextId = if (ids.isEmpty()) it.selectedTextId else null) }
    }

    override fun onStrokesTransformed(updated: List<Stroke>) {
        if (editor.replaceStrokes(updated)) onDocumentChanged()
    }

    // ------------------------------------------------------------------ ink selection actions

    private fun selectedStrokes(): List<Stroke> {
        val ids = _state.value.selectedStrokeIds
        return editor.strokes.filter { it.id in ids }
    }

    fun clearInkSelection() = _state.update { it.copy(selectedStrokeIds = emptySet()) }

    fun copySelection() {
        val selected = selectedStrokes()
        if (selected.isEmpty()) return
        inkClipboard = selected
        _state.update { it.copy(hasInkClipboard = true) }
        _events.trySend(WritingEvent.Message("Copied. Long-press on the page to paste it."))
    }

    fun deleteSelection() {
        val ids = _state.value.selectedStrokeIds
        _state.update { it.copy(selectedStrokeIds = emptySet()) }
        if (ids.isNotEmpty() && editor.erase(ids)) onDocumentChanged()
    }

    fun cutSelection() {
        val selected = selectedStrokes()
        if (selected.isEmpty()) return
        inkClipboard = selected
        _state.update { it.copy(hasInkClipboard = true) }
        deleteSelection()
    }

    /** Pastes the copied ink with its top-left at ([pageX], [pageY]) and selects it. */
    fun pasteInk(pageX: Float, pageY: Float) {
        val clip = inkClipboard
        if (clip.isEmpty() || _state.value.pageId == null) return
        val b = Bounds.unionOf(clip.map { it.bounds })
        val x = pageX.coerceIn(0f, (PageSpec.WIDTH - b.width).coerceAtLeast(0f))
        val y = pageY.coerceIn(0f, (PageSpec.HEIGHT - b.height).coerceAtLeast(0f))
        val move = Affine.translate(x - b.left, y - b.top)
        val now = System.currentTimeMillis()
        val pasted = clip.map { StrokeTransform.apply(it, move, now, UUID.randomUUID().toString()) }
        editor.addStrokes(pasted)
        onDocumentChanged()
        _state.update {
            it.copy(selectedStrokeIds = pasted.mapTo(LinkedHashSet()) { s -> s.id }, selectedTextId = null, draftTextBox = null)
        }
    }

    // ------------------------------------------------------------------ toolbar actions

    fun undo() {
        if (editor.undo()) onDocumentChanged()
    }

    fun redo() {
        if (editor.redo()) onDocumentChanged()
    }

    fun requestClear() = _state.update { it.copy(showClearConfirm = it.strokes.isNotEmpty() || it.textBoxes.isNotEmpty()) }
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

    // ------------------------------------------------------------------ text boxes

    /** Places [text] as a new text box with its top-left near ([pageX], [pageY]) and selects it. */
    fun pasteText(text: String, pageX: Float, pageY: Float) {
        if (text.isBlank() || _state.value.pageId == null) return
        val box = TextBox.forText(UUID.randomUUID().toString(), text.trimEnd(), pageX, pageY, System.currentTimeMillis())
        editor.addTextBox(box)
        onDocumentChanged()
        _state.update { it.copy(selectedTextId = box.id, selectedStrokeIds = emptySet()) }
    }

    fun selectTextBox(id: String?) {
        if (id != null && editor.textBoxes.none { it.id == id }) return
        // Leaving an empty draft discards it (anything typed was committed before this call).
        _state.update {
            it.copy(
                selectedTextId = id,
                draftTextBox = null,
                selectedStrokeIds = if (id != null) emptySet() else it.selectedStrokeIds,
            )
        }
    }

    /** Text tool on empty page: an empty box at ([pageX], [pageY]), selected for typing. */
    fun startNewTextBox(pageX: Float, pageY: Float): String? {
        if (_state.value.pageId == null) return null
        val box = TextBox.forText(UUID.randomUUID().toString(), "", pageX, pageY, System.currentTimeMillis())
        _state.update { it.copy(selectedTextId = box.id, draftTextBox = box, selectedStrokeIds = emptySet()) }
        return box.id
    }

    /** Move, resize or text edit of a box. An emptied box is removed. */
    fun updateTextBox(box: TextBox) {
        val draft = _state.value.draftTextBox
        if (draft != null && box.id == draft.id) {
            if (box.text.isBlank()) {
                _state.update { it.copy(draftTextBox = box) } // moved/resized, still empty
            } else {
                editor.addTextBox(box.copy(modifiedAt = System.currentTimeMillis()))
                _state.update { it.copy(draftTextBox = null) }
                onDocumentChanged()
            }
            return
        }
        if (box.text.isBlank()) {
            deleteTextBox(box.id)
            return
        }
        val current = editor.textBoxes.firstOrNull { it.id == box.id } ?: return
        if (current == box.copy(modifiedAt = current.modifiedAt)) return // e.g. a drag that went nowhere
        if (editor.updateTextBox(box.copy(modifiedAt = System.currentTimeMillis()))) onDocumentChanged()
    }

    fun deleteTextBox(id: String) {
        if (_state.value.draftTextBox?.id == id) {
            _state.update { it.copy(draftTextBox = null, selectedTextId = null) }
            return
        }
        if (editor.removeTextBox(id)) onDocumentChanged()
        _state.update { if (it.selectedTextId == id) it.copy(selectedTextId = null) else it }
    }

    /** Copies the box's text (same clipboard hint as converted text). */
    fun copyTextBox(id: String) {
        editor.textBoxes.firstOrNull { it.id == id }?.let { _events.trySend(WritingEvent.CopyText(it.text)) }
    }

    fun cutTextBox(id: String) {
        copyTextBox(id)
        deleteTextBox(id)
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
