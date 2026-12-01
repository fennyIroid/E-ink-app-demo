package com.example.einkdemo

import android.app.Application
import com.example.einkdemo.di.AppContainer

class EInkDemoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
