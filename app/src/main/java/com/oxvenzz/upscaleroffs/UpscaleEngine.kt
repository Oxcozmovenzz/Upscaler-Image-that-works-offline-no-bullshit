package com.oxvenzz.upscaleroffs

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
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

/** One way of running: which chips to use and how big the pieces are. */
private data class Attempt(val gpu: Boolean, val cpu: Boolean, val tile: Int)

object UpscaleEngine {
    private val _state = MutableStateFlow(UpscaleState())
    val state = _state.asStateFlow()

    @Volatile var model = "fast" // fast, medium, heavy or ultra
    @Volatile var mode = "auto"  // auto, hybrid (CPU+GPU), gpu or cpu
    @Volatile var autoSave = true
    @Volatile var format = "safetensors" // which file the Medium model comes from: safetensors or pth
    @Volatile var visible = true // is the app on screen?
    @Volatile var focused = true // does the app window have focus? (false during Home, Recents, notification panel)
    @Volatile private var cancelled = false

    private val lock = ReentrantLock()
    private var loadedName: String? = null
    private var loadedWantGpu = false
    private var loadedWantCpu = false
    private var loadedMask = 0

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

    /** The model files to load: "medium_pth" when the .pth version is chosen and is in this build. */
    private fun assetFor(context: Context, slot: String): String {
        if (format != "pth") return slot
        val installed = context.assets.list("")?.toSet() ?: emptySet()
        return if ("${slot}_pth.param" in installed) "${slot}_pth" else slot
    }

    /** Returns a mask: 1 = processor model ready, 2 = graphics chip model ready. */
    private fun ensureLoaded(context: Context, name: String, wantGpu: Boolean, wantCpu: Boolean): Int {
        if (loadedName == name && loadedWantGpu == wantGpu && loadedWantCpu == wantCpu) return loadedMask
        loadedName = null
        val mask = NativeUpscaler.load(context.assets, name, wantGpu, wantCpu)
        check(mask != 0) { "Model files could not be loaded" }
        loadedName = name
        loadedWantGpu = wantGpu
        loadedWantCpu = wantCpu
        loadedMask = mask
        return mask
    }

    private fun totalRam(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return info.totalMem
    }

    /** Biggest piece size that still gives at least 8 pieces, so every core has work. */
    private fun tileFor(w: Int, h: Int, sizes: List<Int>): Int =
        sizes.firstOrNull { ((w + it - 1) / it) * ((h + it - 1) / it) >= 8 } ?: sizes.last()

    private fun buildAttempts(context: Context, w: Int, h: Int): List<Attempt> {
        val ram = totalRam(context)
        val hybridSizes = listOf(160, 128, 96).filter { it <= (if (ram >= 5_500_000_000L) 160 else 128) }
        val hybrid = listOf(Attempt(true, true, tileFor(w, h, hybridSizes)), Attempt(false, true, 128))
        val gpu = listOf(Attempt(true, false, 192), Attempt(true, false, 96), Attempt(false, true, 128))
        val cpu = listOf(Attempt(false, true, 128))
        return when (mode) {
            "cpu" -> cpu
            "gpu" -> gpu
            "hybrid" -> hybrid
            else -> if (ram >= 3_200_000_000L) hybrid else gpu
        }
    }

    /**
     * One-time test of how many processor threads are fastest on this phone. Fewer threads win
     * when they are within 8% of the best. The answer is remembered. Returns the thread count.
     */
    private fun tunedThreads(context: Context): Int {
        val cores = NativeUpscaler.cpuCores().coerceAtLeast(1)
        val big = NativeUpscaler.bigCores()
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val key = "cpuThreads_v1_${Build.HARDWARE}_$cores"
        val saved = prefs.getInt(key, 0)
        if (saved in 1..cores) return saved

        update { copy(message = "Tuning for your phone (one time)...") }
        loadedName = null // the test replaces the loaded model
        val mask = NativeUpscaler.load(context.assets, "fast", false, true)
        if ((mask and 1) == 0) return cores
        val candidates = listOf(big, 4, 6, cores).filter { it in 1..cores }.distinct().sorted()
        val times = candidates.mapNotNull { threads ->
            val a = NativeUpscaler.benchmark(threads)
            val b = NativeUpscaler.benchmark(threads)
            if (a > 0 && b > 0) threads to minOf(a, b) else null
        }
        if (times.isEmpty()) return cores
        val best = times.minOf { it.second }
        val chosen = times.first { it.second <= best * 1.08 }.first // list is sorted by thread count
        prefs.edit().putInt(key, chosen).apply()
        return chosen
    }

    private fun etaText(seconds: Double): String = when {
        seconds < 90 -> "~${seconds.toInt().coerceAtLeast(1)} s left"
        else -> "~${(seconds / 60).toInt() + 1} min left"
    }

    /** Runs on its own thread, at normal priority, using every core. */
    fun run(context: Context) {
        val src = _state.value.input ?: return
        if (!lock.tryLock()) return
        val name = assetFor(context, model)
        cancelled = false
        update { copy(busy = true, working = true, progress = 0f, output = null, preview = null,
            message = null, device = "", eta = "", saved = false) }
        try {
            val dst = Bitmap.createBitmap(src.width * 4, src.height * 4, Bitmap.Config.ARGB_8888)
            val start = SystemClock.elapsedRealtime()
            var tuneMs = 0L
            var tuned = 0
            val cores = NativeUpscaler.cpuCores().coerceAtLeast(1)
            var result = 2
            var device = "CPU"
            for (attempt in buildAttempts(context, src.width, src.height)) {
                if (attempt.cpu && tuned == 0) {
                    val t0 = SystemClock.elapsedRealtime()
                    tuned = tunedThreads(context)
                    tuneMs += SystemClock.elapsedRealtime() - t0
                    update { copy(message = null) }
                    if (cancelled) break
                }
                val mask = ensureLoaded(context, name, attempt.gpu, attempt.cpu)
                val useGpu = attempt.gpu && (mask and 2) != 0
                val useCpu = attempt.cpu && (mask and 1) != 0
                if (attempt.gpu && !useGpu) continue // no usable graphics chip: a later CPU attempt follows
                if (!useGpu && !useCpu) continue
                // the graphics chip needs one processor thread to feed it
                val threads = if (useGpu) minOf(tuned, maxOf(1, cores - 1)) else tuned
                device = when {
                    useGpu && useCpu -> "CPU+GPU"
                    useGpu -> "GPU"
                    else -> "CPU"
                }
                update { copy(progress = 0f, device = device, eta = "") }
                val runStart = SystemClock.elapsedRealtime()
                var lastDone = -1
                var lastUi = 0L
                var awaySince = 0L
                result = NativeUpscaler.process(src, dst, { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (done != lastDone || now - lastUi >= 1000) {
                        lastDone = done
                        lastUi = now
                        val left = if (done > 0) (now - runStart) / 1000.0 * (total - done) / done else -1.0
                        update { copy(progress = done.toFloat() / total,
                            eta = if (left >= 0) etaText(left) else eta) }
                    }
                    if (useGpu) {
                        // The graphics chip also draws the screen. While you are away (Home, Back,
                        // Recents, notification panel) it is left alone so the phone stays smooth.
                        // With the processor also working, the processor simply carries on.
                        NativeUpscaler.setGpuPaused(!focused)
                        if (!useCpu) {
                            if (!focused) {
                                if (awaySince == 0L) {
                                    awaySince = now
                                    update { copy(message = "Paused while you are away. Come back to continue.") }
                                } else if (now - awaySince > 20 * 60 * 1000L) {
                                    cancelled = true // away for 20 minutes: give up
                                }
                            } else if (awaySince != 0L) {
                                awaySince = 0L
                                update { copy(message = null) }
                            }
                        }
                    }
                    !cancelled
                }, attempt.tile, threads, useGpu, useCpu)
                NativeUpscaler.setGpuPaused(false)
                if (result != 2) break
            }
            if (cancelled || result == 1) {
                update { copy(message = "Cancelled") }
                return
            }
            check(result == 0) { "Upscaling failed" }
            val seconds = (SystemClock.elapsedRealtime() - start - tuneMs) / 1000.0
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
            NativeUpscaler.setGpuPaused(false)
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
