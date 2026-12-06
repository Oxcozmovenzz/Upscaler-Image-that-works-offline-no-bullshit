package com.oxvenzz.upscaleroffs

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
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
    val working: Boolean = false, // true only while upscaling
    val device: String = "",
    val message: String? = null
)

private val engineLock = Mutex()
private var loadedName: String? = null
private var loadedWantGpu = false
private var loadedMode = 0

class UpscaleViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UpscaleState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    var modelName = "fast" // fast, medium, heavy or ultra
    var cpuOnly = false

    fun pick(uri: Uri) = task {
        _state.value = UpscaleState(busy = true)
        val image = ImageIO.load(getApplication(), uri)
        _state.value = UpscaleState(input = image, busy = true)
    }

    private fun ensureLoaded(name: String, wantGpu: Boolean): Int {
        if (loadedName == name && loadedWantGpu == wantGpu) return loadedMode
        loadedName = null
        val mode = NativeUpscaler.load(getApplication<Application>().assets, name, wantGpu)
        check(mode != 0) { "Model files could not be loaded" }
        loadedName = name
        loadedWantGpu = wantGpu
        loadedMode = mode
        return mode
    }

    fun upscale() = task {
        val src = _state.value.input ?: return@task
        _state.value = _state.value.copy(busy = true, working = true, progress = 0f,
            output = null, message = null, device = "")
        engineLock.withLock {
            val name = modelName
            val dst = Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
            val context = currentCoroutineContext()
            val start = SystemClock.elapsedRealtime()
            // graphics chip first (big tiles, then smaller ones), then the processor
            val attempts = if (cpuOnly) listOf(false to 128)
                           else listOf(true to 192, true to 96, false to 128)
            var result = 2
            var device = "CPU"
            for ((wantGpu, tile) in attempts) {
                val mode = ensureLoaded(name, wantGpu)
                if (wantGpu && mode != 2) continue // no usable graphics chip
                device = if (mode == 2) "GPU" else "CPU"
                _state.value = _state.value.copy(progress = 0f, device = device)
                result = NativeUpscaler.process(src, dst, { done, total ->
                    _state.value = _state.value.copy(progress = done.toFloat() / total)
                    context.isActive
                }, tile)
                if (result != 2) break
            }
            context.ensureActive()
            check(result == 0) { "Upscaling failed" }
            val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
            _state.value = _state.value.copy(output = dst, device = device,
                message = String.format("Done in %.1f s on %s", seconds, device))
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
                _state.value = _state.value.copy(busy = false, working = false)
            }
        }
    }
}
