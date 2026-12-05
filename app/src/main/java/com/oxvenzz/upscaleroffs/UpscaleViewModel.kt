package com.oxvenzz.upscaleroffs

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class UpscaleState(
    val input: Bitmap? = null,
    val output: Bitmap? = null,
    val progress: Float = 0f,
    val busy: Boolean = false,
    val message: String? = null
)

private val engineLock = Mutex()
private var loadedName: String? = null

class UpscaleViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UpscaleState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    var modelName = "fast" // fast or heavy

    fun pick(uri: Uri) = task {
        _state.value = UpscaleState(busy = true)
        val image = ImageIO.load(getApplication(), uri)
        _state.value = UpscaleState(input = image, busy = true)
    }

    fun upscale() = task {
        val src = _state.value.input ?: return@task
        _state.value = _state.value.copy(busy = true, progress = 0f, output = null, message = null)
        engineLock.withLock {
            val name = modelName
            if (loadedName != name) {
                loadedName = null
                check(NativeUpscaler.load(getApplication<Application>().assets, name)) {
                    "Model files could not be loaded"
                }
                loadedName = name
            }
            val dst = Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
            val context = currentCoroutineContext()
            val result = NativeUpscaler.process(src, dst) { done, total ->
                _state.value = _state.value.copy(progress = done.toFloat() / total)
                context.isActive
            }
            context.ensureActive()
            check(result == 0) { "Upscaling failed" }
            _state.value = _state.value.copy(output = dst)
        }
    }

    fun save() = task {
        val image = _state.value.output ?: return@task
        _state.value = _state.value.copy(busy = true)
        ImageIO.save(getApplication(), image)
        _state.value = _state.value.copy(message = "Saved")
    }

    fun cancel() { job?.cancel() }

    private fun task(block: suspend CoroutineScope.() -> Unit) {
        if (job?.isCompleted == false) return
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = _state.value.copy(message = e.message ?: "Something went wrong")
            } finally {
                _state.value = _state.value.copy(busy = false)
            }
        }
    }
}
