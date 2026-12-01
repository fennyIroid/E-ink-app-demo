package com.example.einkdemo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.einkdemo.ui.theme.EInkDemoTheme
import com.example.einkdemo.ui.writing.WritingScreen
import com.example.einkdemo.ui.writing.WritingViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: WritingViewModel by viewModels { WritingViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as EInkDemoApp).container
        setContent {
            EInkDemoTheme {
                WritingScreen(viewModel, container)
            }
        }
    }

    override fun onStop() {
        // Persist outstanding strokes whenever the app leaves the foreground.
        viewModel.flushOnStop()
        super.onStop()
    }
}
