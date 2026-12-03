package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.TextBox

/**
 * Owns the stroke list of the open page and its undo/redo history.
 *
 * Every mutation is a reversible [EditCommand]; the eraser modifies stroke data (it never paints
 * white over ink: touched strokes are cut into the pieces left outside the eraser), so erasing can be undone exactly like writing.
 */
class PageEditor(private val maxHistory: Int = 300) {

    var strokes: List<Stroke> = emptyList()
        private set

    /** Typed text on the page; shares the undo history with the ink. */
    var textBoxes: List<TextBox> = emptyList()
        private set

    private val undoStack = ArrayDeque<EditCommand>()
    private val redoStack = ArrayDeque<EditCommand>()

    // An eraser gesture is one undoable command even though strokes change one by one:
    // the list before the gesture's first change (null = no gesture or nothing changed yet).
    private var eraseSession = false
    private var beforeErase: List<Stroke>? = null

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun reset(initial: List<Stroke>, initialText: List<TextBox> = emptyList()) {
        strokes = initial.toList()
        textBoxes = initialText.toList()
        undoStack.clear()
        redoStack.clear()
        eraseSession = false
        beforeErase = null
    }

    fun addStroke(stroke: Stroke) = execute(EditCommand.AddStroke(stroke))

    /** Adds several strokes as one undo step (e.g. pasted ink). */
    fun addStrokes(added: List<Stroke>) {
        if (added.isNotEmpty()) execute(EditCommand.AddStrokes(added))
    }

    /**
     * Replaces strokes that share an id with one in [updated], in place (z-order kept), as one
     * undo step: moving, resizing or rotating a selection. @return true when anything changed.
     */
    fun replaceStrokes(updated: List<Stroke>): Boolean {
        val byId = updated.associateBy { it.id }
        if (strokes.none { it.id in byId }) return false
        endErase()
        val before = strokes
        val after = before.map { byId[it.id] ?: it }
        strokes = after
        pushHistory(EditCommand.ReplaceStrokes(before, after))
        return true
    }

    fun beginErase() {
        endErase()
        eraseSession = true
    }

    /** Removes [ids] whole. @return true when anything was removed. */
    fun erase(ids: Collection<String>): Boolean = applyErase(ids.associateWith { emptyList() })

    /**
     * Replaces each stroke id in [replacements] by its remaining pieces, in place (z-order kept);
     * an empty list removes the stroke. @return true when anything changed.
     */
    fun applyErase(replacements: Map<String, List<Stroke>>): Boolean {
        if (replacements.isEmpty() || strokes.none { it.id in replacements }) return false
        val before = strokes
        val result = ArrayList<Stroke>(strokes.size + replacements.size)
        for (s in strokes) {
            val pieces = replacements[s.id]
            if (pieces == null) result.add(s) else result.addAll(pieces)
        }
        strokes = result
        if (eraseSession) {
            if (beforeErase == null) beforeErase = before
        } else {
            pushHistory(EditCommand.ReplaceStrokes(before, result))
        }
        return true
    }

    fun endErase() {
        val before = beforeErase
        eraseSession = false
        beforeErase = null
        if (before != null) pushHistory(EditCommand.ReplaceStrokes(before, strokes))
    }

    fun clear(): Boolean {
        if (strokes.isEmpty() && textBoxes.isEmpty()) return false
        execute(EditCommand.ClearPage(strokes, textBoxes))
        return true
    }

    fun addTextBox(box: TextBox) = execute(EditCommand.AddText(box))

    /** Replaces the box with the same id (move, resize, edit). @return false if unknown or unchanged. */
    fun updateTextBox(box: TextBox): Boolean {
        val before = textBoxes.firstOrNull { it.id == box.id } ?: return false
        if (before == box) return false
        execute(EditCommand.UpdateText(before, box))
        return true
    }

    fun removeTextBox(id: String): Boolean {
        val index = textBoxes.indexOfFirst { it.id == id }
        if (index < 0) return false
        execute(EditCommand.RemoveText(textBoxes[index], index))
        return true
    }

    fun undo(): Boolean {
        endErase()
        val cmd = undoStack.removeLastOrNull() ?: return false
        strokes = cmd.revert(strokes)
        textBoxes = cmd.revertText(textBoxes)
        redoStack.addLast(cmd)
        return true
    }

    fun redo(): Boolean {
        endErase()
        val cmd = redoStack.removeLastOrNull() ?: return false
        strokes = cmd.apply(strokes)
        textBoxes = cmd.applyText(textBoxes)
        undoStack.addLast(cmd)
        return true
    }

    private fun execute(cmd: EditCommand) {
        endErase()
        strokes = cmd.apply(strokes)
        textBoxes = cmd.applyText(textBoxes)
        pushHistory(cmd)
    }

    private fun pushHistory(cmd: EditCommand) {
        undoStack.addLast(cmd)
        while (undoStack.size > maxHistory) undoStack.removeFirst()
        redoStack.clear()
    }
}

sealed interface EditCommand {
    // Ink commands leave text alone and vice versa; returning the same list instance tells the
    // canvas nothing needs redrawing.
    fun apply(list: List<Stroke>): List<Stroke> = list
    fun revert(list: List<Stroke>): List<Stroke> = list
    fun applyText(list: List<TextBox>): List<TextBox> = list
    fun revertText(list: List<TextBox>): List<TextBox> = list

    data class AddStroke(val stroke: Stroke) : EditCommand {
        override fun apply(list: List<Stroke>) = list + stroke
        override fun revert(list: List<Stroke>) = list.filterNot { it.id == stroke.id }
    }

    data class AddStrokes(val strokes: List<Stroke>) : EditCommand {
        override fun apply(list: List<Stroke>) = list + strokes
        override fun revert(list: List<Stroke>): List<Stroke> {
            val ids = strokes.mapTo(HashSet()) { it.id }
            return list.filterNot { it.id in ids }
        }
    }

    /** A whole-list change (an eraser gesture or a selection transform); history is linear, so snapshots are exact. */
    class ReplaceStrokes(val before: List<Stroke>, val after: List<Stroke>) : EditCommand {
        override fun apply(list: List<Stroke>) = after
        override fun revert(list: List<Stroke>) = before
    }

    data class ClearPage(val previous: List<Stroke>, val previousText: List<TextBox> = emptyList()) : EditCommand {
        override fun apply(list: List<Stroke>) = if (previous.isEmpty()) list else emptyList()
        override fun revert(list: List<Stroke>) = if (previous.isEmpty()) list else previous + list
        override fun applyText(list: List<TextBox>) = if (previousText.isEmpty()) list else emptyList()
        override fun revertText(list: List<TextBox>) = if (previousText.isEmpty()) list else previousText + list
    }

    data class AddText(val box: TextBox) : EditCommand {
        override fun applyText(list: List<TextBox>) = list + box
        override fun revertText(list: List<TextBox>) = list.filterNot { it.id == box.id }
    }

    data class UpdateText(val before: TextBox, val after: TextBox) : EditCommand {
        override fun applyText(list: List<TextBox>) = list.map { if (it.id == before.id) after else it }
        override fun revertText(list: List<TextBox>) = list.map { if (it.id == after.id) before else it }
    }

    data class RemoveText(val box: TextBox, val index: Int) : EditCommand {
        override fun applyText(list: List<TextBox>) = list.filterNot { it.id == box.id }
        override fun revertText(list: List<TextBox>) =
            list.toMutableList().apply { add(index.coerceIn(0, size), box) }
    }
}
