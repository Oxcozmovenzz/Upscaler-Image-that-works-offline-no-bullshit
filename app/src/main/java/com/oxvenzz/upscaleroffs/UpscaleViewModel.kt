package com.oxvenzz.upscaleroffs

import android.app.Application
import android.graphics.Rect
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Thin layer: the real work lives in UpscaleEngine. */
class UpscaleViewModel(app: Application) : AndroidViewModel(app) {
    val state = UpscaleEngine.state

    var modelName: String
        get() = UpscaleEngine.model
        set(value) { UpscaleEngine.model = value }
    var mode: String
        get() = UpscaleEngine.mode
        set(value) { UpscaleEngine.mode = value }
    var autoSave: Boolean
        get() = UpscaleEngine.autoSave
        set(value) { UpscaleEngine.autoSave = value }
    var format: String
        get() = UpscaleEngine.format
        set(value) { UpscaleEngine.format = value }

    fun pick(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) { UpscaleEngine.pick(getApplication(), uri) }
    }

    fun upscale() {
        val s = UpscaleEngine.state.value
        if (s.input == null || s.busy) return
        val context = getApplication<Application>()
        Thread { UpscaleEngine.run(context) }.also { it.name = "upscale" }.start()
    }

    /** Upscales only a small square (null = the last one, or the middle of the photo). */
    fun cropTest(square: Rect?) {
        val s = UpscaleEngine.state.value
        if (s.input == null || s.busy) return
        val context = getApplication<Application>()
        Thread { UpscaleEngine.runCrop(context, square) }.also { it.name = "crop" }.start()
    }

    /** "full", "select" or "crop". */
    fun setView(view: String) = UpscaleEngine.setView(view)

    fun save() {
        viewModelScope.launch(Dispatchers.IO) { UpscaleEngine.save(getApplication()) }
    }

    fun cancel() = UpscaleEngine.cancel()
}
