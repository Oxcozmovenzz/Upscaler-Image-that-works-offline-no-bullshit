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
    /** 0 = failed, 1 = processor, 2 = graphics chip */
    external fun load(assets: AssetManager, name: String, allowGpu: Boolean): Int
    /** 0 = ok, 1 = cancelled, 2 = failed */
    external fun process(src: Bitmap, dst: Bitmap, progress: Progress, tile: Int): Int
    /** Frees the model and the graphics memory right away. */
    external fun release()
}
