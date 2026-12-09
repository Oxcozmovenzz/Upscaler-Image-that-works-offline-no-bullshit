package com.oxvenzz.upscaleroffs

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder

/** A song as 16-bit stereo at 44.1 kHz. */
class Pcm(val left: ShortArray, val right: ShortArray) {
    val frames: Int get() = left.size
}

/** Reads any audio (or the sound of a video) the phone can play and returns it as 44.1 kHz stereo. */
object AudioDecoder {
    private class Growing(start: Int) {
        var data = ShortArray(maxOf(start, 1 shl 16))
        var size = 0
        fun add(v: Short) {
            if (size == data.size) data = data.copyOf(data.size + data.size / 2)
            data[size++] = v
        }
        fun finish(): ShortArray = if (size == data.size) data else data.copyOf(size)
    }

    fun decode(context: Context, uri: Uri, progress: (Float) -> Unit, cancelled: () -> Boolean): Pcm? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { track = i; break }
            }
            require(track >= 0) { "No audio found in this file" }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            var rate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else StemMath.RATE
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            val guess = ((durationUs / 1_000_000.0) * rate * 1.02).toLong().coerceIn(0L, 200_000_000L).toInt()
            val left = Growing(guess)
            val right = Growing(guess)
            var floatPcm = false

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (cancelled()) return null
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = requireNotNull(decoder.getInputBuffer(index))
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val time = extractor.sampleTime
                            decoder.queueInputBuffer(index, 0, size, time, 0)
                            if (durationUs > 0) progress((time.toFloat() / durationUs).coerceIn(0f, 1f))
                            extractor.advance()
                        }
                    }
                }
                val out = decoder.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    val buffer = decoder.getOutputBuffer(out)
                    if (buffer != null && info.size > 0) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.order(ByteOrder.nativeOrder())
                        if (floatPcm) {
                            val floats = buffer.asFloatBuffer()
                            while (floats.remaining() >= channels) {
                                val l = floats.get()
                                val r = if (channels > 1) floats.get() else l
                                for (extra in 2 until channels) floats.get()
                                left.add(StemMath.toPcm16(l).toShort())
                                right.add(StemMath.toPcm16(r).toShort())
                            }
                        } else {
                            val shorts = buffer.asShortBuffer()
                            while (shorts.remaining() >= channels) {
                                val l = shorts.get()
                                val r = if (channels > 1) shorts.get() else l
                                for (extra in 2 until channels) shorts.get()
                                left.add(l)
                                right.add(r)
                            }
                        }
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val changed = decoder.outputFormat
                    if (changed.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (changed.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    floatPcm = changed.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        changed.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                }
            }
            require(left.size > 0) { "The audio in this file could not be read" }
            val l = StemMath.resample(left.finish(), rate, StemMath.RATE)
            val r = StemMath.resample(right.finish(), rate, StemMath.RATE)
            return Pcm(l, r)
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }
    }
}
