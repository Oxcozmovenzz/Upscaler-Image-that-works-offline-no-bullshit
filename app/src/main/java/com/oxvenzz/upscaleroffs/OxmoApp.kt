package com.oxvenzz.upscaleroffs

import android.app.Application

class OxmoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
