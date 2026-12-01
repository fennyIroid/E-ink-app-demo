package com.example.einkdemo.recognition

import com.example.einkdemo.domain.model.Stroke

sealed interface ModelStatus {
    data object Unknown : ModelStatus
    data object NotDownloaded : ModelStatus
    data object Downloading : ModelStatus
    /** Model is on the device: recognition works offline. */
    data object Ready : ModelStatus
    data class Unavailable(val reason: String) : ModelStatus
}

data class RecognitionCandidate(val text: String, val score: Float?)

data class RecognitionOutput(
    val candidates: List<RecognitionCandidate>,
    val durationMs: Long,
    val engine: String,
    val strokeCount: Int,
)

/**
 * Recognition Adapter (spec section 6). Accepts structured stroke data, never screenshots,
 * so engines can be swapped (other on-device engine, commercial SDK, image OCR fallback).
 */
interface HandwritingRecognizer {
    val engineName: String
    val languageTag: String
    suspend fun modelStatus(): ModelStatus
    suspend fun downloadModel()
    /** Strokes are in writing order and page coordinates. */
    suspend fun recognize(strokes: List<Stroke>, preContext: String = ""): RecognitionOutput
    fun close()
}
