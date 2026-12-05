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
    external fun load(assets: AssetManager, name: String): Boolean
    external fun process(src: Bitmap, dst: Bitmap, progress: Progress): Int
}
