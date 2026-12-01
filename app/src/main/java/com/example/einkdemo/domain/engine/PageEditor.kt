package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.Stroke

/**
 * Owns the stroke list of the open page and its undo/redo history.
 *
 * Every mutation is a reversible [EditCommand]; the eraser modifies stroke data (it never paints
 * white over ink), so erasing can be undone exactly like writing.
 */
class PageEditor(private val maxHistory: Int = 300) {

    var strokes: List<Stroke> = emptyList()
        private set

    private val undoStack = ArrayDeque<EditCommand>()
    private val redoStack = ArrayDeque<EditCommand>()

    // An eraser gesture is one undoable command even though strokes disappear one by one.
    private var eraseSession: MutableList<IndexedStroke>? = null

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    fun reset(initial: List<Stroke>) {
        strokes = initial.toList()
        undoStack.clear()
        redoStack.clear()
        eraseSession = null
    }

    fun addStroke(stroke: Stroke) = execute(EditCommand.AddStroke(stroke))

    fun beginErase() {
        endErase()
        eraseSession = ArrayList()
    }

    /** Removes [ids] immediately (live feedback). @return true when anything was removed. */
    fun erase(ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return false
        val idSet = ids.toHashSet()
        val removed = ArrayList<IndexedStroke>()
        val remaining = ArrayList<Stroke>(strokes.size)
        // Indices are recorded relative to the list at the moment of removal, and reverted
        // in reverse order, which restores the exact original z-order.
        var shift = 0
        strokes.forEachIndexed { index, stroke ->
            if (stroke.id in idSet) {
                removed.add(IndexedStroke(index - shift, stroke))
                shift++
            } else {
                remaining.add(stroke)
            }
        }
        if (removed.isEmpty()) return false
        strokes = remaining
        val session = eraseSession
        if (session != null) {
            session.addAll(removed)
        } else {
            pushHistory(EditCommand.RemoveStrokes(removed))
        }
        return true
    }

    fun endErase() {
        val session = eraseSession ?: return
        eraseSession = null
        if (session.isNotEmpty()) pushHistory(EditCommand.RemoveStrokes(session.toList()))
    }

    fun clear(): Boolean {
        if (strokes.isEmpty()) return false
        execute(EditCommand.ClearPage(strokes))
        return true
    }

    fun undo(): Boolean {
        endErase()
        val cmd = undoStack.removeLastOrNull() ?: return false
        strokes = cmd.revert(strokes)
        redoStack.addLast(cmd)
        return true
    }

    fun redo(): Boolean {
        endErase()
        val cmd = redoStack.removeLastOrNull() ?: return false
        strokes = cmd.apply(strokes)
        undoStack.addLast(cmd)
        return true
    }

    private fun execute(cmd: EditCommand) {
        endErase()
        strokes = cmd.apply(strokes)
        pushHistory(cmd)
    }

    private fun pushHistory(cmd: EditCommand) {
        undoStack.addLast(cmd)
        while (undoStack.size > maxHistory) undoStack.removeFirst()
        redoStack.clear()
    }
}

data class IndexedStroke(val index: Int, val stroke: Stroke)

sealed interface EditCommand {
    fun apply(list: List<Stroke>): List<Stroke>
    fun revert(list: List<Stroke>): List<Stroke>

    data class AddStroke(val stroke: Stroke) : EditCommand {
        override fun apply(list: List<Stroke>) = list + stroke
        override fun revert(list: List<Stroke>) = list.filterNot { it.id == stroke.id }
    }

    /** [removed] is in removal order, each index relative to the list at that moment. */
    data class RemoveStrokes(val removed: List<IndexedStroke>) : EditCommand {
        override fun apply(list: List<Stroke>): List<Stroke> {
            val ids = removed.mapTo(HashSet()) { it.stroke.id }
            return list.filterNot { it.id in ids }
        }

        override fun revert(list: List<Stroke>): List<Stroke> {
            val result = list.toMutableList()
            for (item in removed.asReversed()) {
                result.add(item.index.coerceIn(0, result.size), item.stroke)
            }
            return result
        }
    }

    data class ClearPage(val previous: List<Stroke>) : EditCommand {
        override fun apply(list: List<Stroke>) = emptyList<Stroke>()
        override fun revert(list: List<Stroke>) = previous + list
    }
}
