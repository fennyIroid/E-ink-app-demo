package com.example.einkdemo.di

import android.content.Context
import com.example.einkdemo.data.local.db.AppDatabase
import com.example.einkdemo.data.local.file.StrokeFileStore
import com.example.einkdemo.data.preferences.EditorPreferences
import com.example.einkdemo.data.repository.LocalNotebookRepository
import com.example.einkdemo.data.repository.NotebookRepository
import com.example.einkdemo.diagnostics.PerformanceMonitor
import com.example.einkdemo.eink.EinkAdapterFactory
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.input.InputCapabilities
import com.example.einkdemo.recognition.HandwritingRecognizer
import com.example.einkdemo.recognition.MlKitDigitalInkRecognizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Manual dependency container (keeps the POC free of a DI framework).
 * Hardware-specific pieces (E-Ink adapter, recogniser) are swapped here only.
 */
class  AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** Outlives screens, so in-flight saves complete even if the activity is destroyed. */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val performanceMonitor = PerformanceMonitor()

    val einkAdapter: EinkDisplayAdapter by lazy { EinkAdapterFactory.create(performanceMonitor) }

    val inputCapabilities: InputCapabilities by lazy { InputCapabilities.detect() }

    val editorPreferences by lazy { EditorPreferences(appContext) }

    private val database by lazy { AppDatabase.create(appContext) }

    val notebookRepository: NotebookRepository by lazy {
        LocalNotebookRepository(database, StrokeFileStore(File(appContext.filesDir, "notebooks")))
    }

    val recognizer: HandwritingRecognizer by lazy { MlKitDigitalInkRecognizer("en-US") }
}
