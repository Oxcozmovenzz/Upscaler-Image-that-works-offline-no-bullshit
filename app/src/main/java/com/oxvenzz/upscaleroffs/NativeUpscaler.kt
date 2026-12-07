package com.oxvenzz.upscaleroffs

import android.content.res.AssetManager
import android.graphics.Bitmap
import androidx.annotation.Keep

@Keep
fun interface Progress {
    fun onProgress(done: Int, total: Int): Boolean // return false to cancel
}

object NativeUpscaler {
    init { System.loadLibrary("upscaler") }

    /** Returns a mask: bit 1 = processor model loaded, bit 2 = graphics chip model loaded, 0 = nothing. */
    external fun load(assets: AssetManager, name: String, wantGpu: Boolean, wantCpu: Boolean): Int

    /** 0 = ok, 1 = cancelled, 2 = failed */
    external fun process(
        src: Bitmap, dst: Bitmap, progress: Progress,
        tile: Int, threads: Int, useGpu: Boolean, useCpu: Boolean
    ): Int

    /** While true the graphics chip takes no new tiles (the processor carries on). */
    external fun setGpuPaused(paused: Boolean)

    external fun cpuCores(): Int
    external fun bigCores(): Int

    /** Time in microseconds for a small test tile with this many threads, -1 on failure. */
    external fun benchmark(threads: Int): Int

    /** Frees the model and the graphics memory right away. */
    external fun release()
}
