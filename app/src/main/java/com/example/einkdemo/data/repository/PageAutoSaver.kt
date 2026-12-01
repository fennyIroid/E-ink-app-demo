package com.example.einkdemo.data.repository

import com.example.einkdemo.domain.model.PageSnapshot
import com.example.einkdemo.domain.model.SaveResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Background autosave that never blocks the pen-input thread.
 *
 * Requests are conflated: during fast writing only the newest snapshot is written. Runs in an
 * application-scoped coroutine so a save that is in flight survives the screen being destroyed.
 */
class PageAutoSaver(
    scope: CoroutineScope,
    private val save: suspend (PageSnapshot) -> SaveResult,
    private val onSaving: () -> Unit,
    private val onSaved: (PageSnapshot, SaveResult) -> Unit,
    private val onError: (PageSnapshot, Throwable) -> Unit,
    private val coalesceMs: Long = 250,
) {
    private val requests = Channel<PageSnapshot>(Channel.CONFLATED)
    private val mutex = Mutex()
    private val savedVersions = HashMap<String, Long>()

    init {
        scope.launch {
            for (first in requests) {
                delay(coalesceMs)
                val latest = requests.tryReceive().getOrNull() ?: first
                persist(latest)
            }
        }
    }

    fun request(snapshot: PageSnapshot) {
        requests.trySend(snapshot)
    }

    /** Saves [snapshot] now unless an equal or newer version is already on disk. */
    suspend fun flush(snapshot: PageSnapshot): SaveResult? = persist(snapshot)

    private suspend fun persist(snapshot: PageSnapshot): SaveResult? = mutex.withLock {
        val saved = savedVersions[snapshot.pageId]
        if (saved != null && saved >= snapshot.version) return@withLock null
        onSaving()
        try {
            val result = save(snapshot)
            savedVersions[snapshot.pageId] = snapshot.version
            onSaved(snapshot, result)
            result
        } catch (t: Throwable) {
            onError(snapshot, t)
            null
        }
    }

    /** Marks a freshly loaded page as already persisted at [version]. */
    suspend fun markClean(pageId: String, version: Long) = mutex.withLock {
        savedVersions[pageId] = version
    }
}
