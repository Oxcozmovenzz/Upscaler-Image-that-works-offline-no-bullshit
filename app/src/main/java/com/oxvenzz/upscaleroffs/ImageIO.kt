package com.oxvenzz.upscaleroffs

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore

object ImageIO {
    private const val MAX_PIXELS = 2_000_000L // the result has 16x more pixels, so keep this modest

    fun load(context: Context, uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            require(info.size.width.toLong() * info.size.height <= MAX_PIXELS) { "Photo too large: keep it under about 2 megapixels (for example 1400 x 1400)" }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, false)
    }

    fun save(context: Context, bitmap: Bitmap): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "upscaled_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Upscaler")
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        resolver.openOutputStream(uri).use {
            check(it != null && bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Save failed" }
        }
        return uri
    }
}
