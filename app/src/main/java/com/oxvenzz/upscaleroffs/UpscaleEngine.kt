package com.oxvenzz.upscaleroffs

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.locks.ReentrantLock

data class UpscaleState(
    val input: Bitmap? = null,
    val output: Bitmap? = null,   // full size result (freed after saving, when you leave the app)
    val preview: Bitmap? = null,  // small copy for the screen
    val progress: Float = 0f,
    val busy: Boolean = false,
    val working: Boolean = false, // true only while upscaling
    val device: String = "",
    val eta: String = "",
    val saved: Boolean = false,
    val message: String? = null
)

object UpscaleEngine {
    private val _state = MutableStateFlow(UpscaleState())
    val state = _state.asStateFlow()

    @Volatile var model = "fast" // fast, medium, heavy or ultra
    @Volatile var cpuOnly = false
    @Volatile var autoSave = true
    @Volatile var visible = true // is the app on screen?
    @Volatile var focused = true // does the app window have focus? (false during Home, Recents, notification panel)
    @Volatile private var cancelled = false

    private val lock = ReentrantLock()
    private var loadedName: String? = null
    private var loadedWantGpu = false
    private var loadedMode = 0

    private fun update(change: UpscaleState.() -> UpscaleState) {
        synchronized(this) { _state.value = _state.value.change() }
    }

    fun cancel() { cancelled = true }

    fun pick(context: Context, uri: Uri) {
        if (_state.value.working) return
        try {
            update { UpscaleState(busy = true) }
            val image = ImageIO.load(context, uri)
            update { UpscaleState(input = image) }
        } catch (e: Throwable) {
            update { copy(busy = false, message = e.message ?: "Could not open the image") }
        }
    }

    fun save(context: Context) {
        val image = _state.value.output ?: return
        if (_state.value.working || _state.value.saved) return
        try {
            update { copy(busy = true, message = "Saving...") }
            ImageIO.save(context, image)
            update { copy(busy = false, saved = true, message = "Saved to Pictures/Upscaler") }
        } catch (e: Throwable) {
            update { copy(busy = false, message = e.message ?: "Save failed") }
        }
    }

    private fun ensureLoaded(context: Context, name: String, wantGpu: Boolean): Int {
        if (loadedName == name && loadedWantGpu == wantGpu) return loadedMode
        loadedName = null
        val mode = NativeUpscaler.load(context.assets, name, wantGpu)
        check(mode != 0) { "Model files could not be loaded" }
        loadedName = name
        loadedWantGpu = wantGpu
        loadedMode = mode
        return mode
    }

    private fun etaText(seconds: Double): String = when {
        seconds < 90 -> "~${seconds.toInt().coerceAtLeast(1)} s left"
        else -> "~${(seconds / 60).toInt() + 1} min left"
    }

    /** Runs on its own thread, at normal priority, using every core. */
    fun run(context: Context) {
        val src = _state.value.input ?: return
        if (!lock.tryLock()) return
        val name = model
        cancelled = false
        update { copy(busy = true, working = true, progress = 0f, output = null, preview = null,
            message = null, device = "", eta = "", saved = false) }
        try {
            val dst = Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
            val start = SystemClock.elapsedRealtime()
            // graphics chip first (big tiles, then smaller ones), then the processor
            val attempts = if (cpuOnly) listOf(false to 128)
                           else listOf(true to 192, true to 96, false to 128)
            var result = 2
            var device = "CPU"
            for ((wantGpu, tile) in attempts) {
                val mode = ensureLoaded(context, name, wantGpu)
                if (wantGpu && mode != 2) continue // no usable graphics chip
                device = if (mode == 2) "GPU" else "CPU"
                update { copy(progress = 0f, device = device, eta = "") }
                val runStart = SystemClock.elapsedRealtime()
                result = NativeUpscaler.process(src, dst, { done, total ->
                    val left = (SystemClock.elapsedRealtime() - runStart) / 1000.0 * (total - done) / done
                    update { copy(progress = done.toFloat() / total, eta = etaText(left)) }
                    if (mode == 2 && !focused) {
                        // The graphics chip also draws the screen. While you are away (Home, Back,
                        // Recents, notification panel) stop using it so the phone stays smooth.
                        update { copy(message = "Paused while you are away. Come back to continue.") }
                        var waits = 0
                        while (!focused && !cancelled && waits < 6000) { // up to 20 minutes
                            Thread.sleep(200)
                            waits++
                        }
                        if (!focused) cancelled = true
                        update { copy(message = null) }
                    }
                    !cancelled
                }, tile)
                if (result != 2) break
            }
            if (cancelled || result == 1) {
                update { copy(message = "Cancelled") }
                return
            }
            check(result == 0) { "Upscaling failed" }
            val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
            var message = String.format("Done in %.1f s on %s", seconds, device)

            // a small copy for the screen: drawing a huge bitmap is slow and hogs memory
            val scale = minOf(1f, 2048f / maxOf(dst.width, dst.height))
            val preview = if (scale < 1f)
                Bitmap.createScaledBitmap(dst, (dst.width * scale).toInt(), (dst.height * scale).toInt(), true)
            else dst
            update { copy(output = dst, preview = preview, device = device, eta = "",
                message = if (autoSave) "$message · saving..." else message) }

            var saved = false
            if (autoSave) {
                try {
                    ImageIO.save(context, dst)
                    saved = true
                    message += " · saved to your gallery"
                } catch (e: Throwable) {
                    message += " · could not save, use Save"
                }
            }
            update { copy(saved = saved, message = message) }
        } catch (e: Throwable) {
            update { copy(message = e.message ?: "Something went wrong") }
        } finally {
            update { copy(busy = false, working = false, eta = "") }
            lock.unlock()
        }
    }

    /**
     * Called when the app leaves the screen. Frees the model, the graphics memory and the
     * big result (if it is already saved), so the rest of the phone stays smooth.
     */
    fun releaseLater() {
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            Thread.sleep(4000) // let the app switch animation finish first, and allow the photo picker
            if (visible || _state.value.working) return@Thread
            if (!lock.tryLock()) return@Thread
            try {
                NativeUpscaler.release()
                loadedName = null
                if (_state.value.saved && _state.value.output != null) update { copy(output = null) }
            } finally {
                lock.unlock()
            }
            System.gc()
        }.start()
    }
}
