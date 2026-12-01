package com.example.einkdemo.recognition

import android.os.SystemClock
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.Stroke
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.google.mlkit.vision.digitalink.recognition.RecognitionContext
import com.google.mlkit.vision.digitalink.recognition.WritingArea
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Google ML Kit Digital Ink Recognition. Runs fully on-device once the language model
 * (~20 MB) has been downloaded; the download itself needs internet once.
 */
class MlKitDigitalInkRecognizer(
    override val languageTag: String = "en-US",
) : HandwritingRecognizer {

    override val engineName = "ML Kit Digital Ink ($languageTag)"

    private val modelManager by lazy { RemoteModelManager.getInstance() }
    private val model: DigitalInkRecognitionModel by lazy {
        val id = runCatching { DigitalInkRecognitionModelIdentifier.fromLanguageTag(languageTag) }.getOrNull()
            ?: DigitalInkRecognitionModelIdentifier.EN_US
        DigitalInkRecognitionModel.builder(id).build()
    }
    private var client: DigitalInkRecognizer? = null

    override suspend fun modelStatus(): ModelStatus = try {
        if (modelManager.isModelDownloaded(model).awaitResult() == true) ModelStatus.Ready else ModelStatus.NotDownloaded
    } catch (e: Exception) {
        ModelStatus.Unavailable(e.message ?: e.javaClass.simpleName)
    }

    override suspend fun downloadModel() {
        modelManager.download(model, DownloadConditions.Builder().build()).awaitResult()
    }

    override suspend fun recognize(strokes: List<Stroke>, preContext: String): RecognitionOutput {
        val start = SystemClock.elapsedRealtime()
        val ink = withContext(Dispatchers.Default) { buildInk(strokes) }
        val context = RecognitionContext.builder()
            .setPreContext(preContext)
            .setWritingArea(WritingArea(PageSpec.WIDTH, PageSpec.HEIGHT))
            .build()
        val result = recognizer().recognize(ink, context).awaitResult()
            ?: throw IllegalStateException("Recognizer returned no result")
        val candidates = result.candidates.map { RecognitionCandidate(it.text, it.score) }
        return RecognitionOutput(candidates, SystemClock.elapsedRealtime() - start, engineName, strokes.size)
    }

    private fun recognizer(): DigitalInkRecognizer =
        client ?: DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).build())
            .also { client = it }

    private fun buildInk(strokes: List<Stroke>): Ink {
        val builder = Ink.builder()
        for (s in strokes) {
            val p = s.points
            if (p.size == 0) continue
            val sb = Ink.Stroke.builder()
            for (i in 0 until p.size) {
                sb.addPoint(Ink.Point.create(p.x[i], p.y[i], s.createdAt + p.timeOffsetMs[i]))
            }
            builder.addStroke(sb.build())
        }
        return builder.build()
    }

    override fun close() {
        client?.close()
        client = null
    }
}

/** Minimal Task -> coroutine bridge (avoids an extra dependency). */
internal suspend fun <T> Task<T>.awaitResult(): T? = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        when {
            task.isCanceled -> cont.cancel()
            task.isSuccessful -> cont.resume(task.result)
            else -> cont.resumeWithException(task.exception ?: IllegalStateException("Task failed"))
        }
    }
}
