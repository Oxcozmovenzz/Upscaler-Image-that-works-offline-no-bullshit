package com.oxvenzz.upscaleroffs

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Plain Kotlin helpers for stem separation (no Android classes, so they can be tested on their own). */
object StemMath {
    const val RATE = 44100

    /** Triangular weights, the same shape Demucs uses to blend overlapping pieces (peak 1.0 in the middle). */
    fun weights(len: Int): FloatArray {
        val half = len / 2
        val peak = maxOf(half, len - half).toFloat()
        return FloatArray(len) { i -> (if (i < half) i + 1 else len - i) / peak }
    }

    /** Header of a 16-bit PCM WAV file with a known number of frames. */
    fun wavHeader(frames: Long, channels: Int, rate: Int): ByteArray {
        val dataBytes = frames * channels * 2
        val out = ByteArray(44)
        fun int(at: Int, v: Long) { for (k in 0 until 4) out[at + k] = ((v shr (8 * k)) and 0xFF).toByte() }
        fun short(at: Int, v: Int) { out[at] = (v and 0xFF).toByte(); out[at + 1] = ((v shr 8) and 0xFF).toByte() }
        "RIFF".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        int(4, 36 + dataBytes)
        "WAVE".forEachIndexed { i, c -> out[8 + i] = c.code.toByte() }
        "fmt ".forEachIndexed { i, c -> out[12 + i] = c.code.toByte() }
        int(16, 16)
        short(20, 1)
        short(22, channels)
        int(24, rate.toLong())
        int(28, rate.toLong() * channels * 2)
        short(32, channels * 2)
        short(34, 16)
        "data".forEachIndexed { i, c -> out[36 + i] = c.code.toByte() }
        int(40, dataBytes)
        return out
    }

    /**
     * Resamples 16-bit audio with a windowed-sinc filter (Blackman window, 2048 sub-sample phases).
     * Used only when a song is not already at 44.1 kHz.
     */
    fun resample(src: ShortArray, inRate: Int, outRate: Int): ShortArray {
        if (inRate == outRate) return src
        val ratio = inRate.toDouble() / outRate
        val cutoff = min(1.0, outRate.toDouble() / inRate)   // lower the cutoff when going down
        val half = ceil(16.0 / cutoff).toInt()               // filter reach in input samples
        val taps = half * 2
        val phases = 2048
        val table = FloatArray((phases + 1) * taps)
        for (p in 0..phases) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            val row = p * taps
            for (t in 0 until taps) {
                val x = (t - half + 1) - frac                // distance from the output position
                val sinc = if (x == 0.0) 1.0 else sin(PI * x * cutoff) / (PI * x * cutoff)
                val w = x / half                              // -1..1 over the filter reach
                val window = if (w <= -1.0 || w >= 1.0) 0.0
                else 0.42 + 0.5 * cos(PI * w) + 0.08 * cos(2 * PI * w)
                val v = sinc * window * cutoff
                table[row + t] = v.toFloat()
                sum += v
            }
            for (t in 0 until taps) table[row + t] = (table[row + t] / sum).toFloat()
        }
        val outLen = (src.size / ratio).toInt()
        val out = ShortArray(outLen)
        for (n in 0 until outLen) {
            val pos = n * ratio
            val base = pos.toInt()
            val p = ((pos - base) * phases).roundToInt()
            val row = p * taps
            val first = base - half + 1
            var acc = 0f
            if (first >= 0 && first + taps <= src.size) {
                for (t in 0 until taps) acc += table[row + t] * src[first + t]
            } else {
                for (t in 0 until taps) {
                    val i = first + t
                    if (i >= 0 && i < src.size) acc += table[row + t] * src[i]
                }
            }
            out[n] = acc.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Which slot a model file belongs to (true = 6 stems, false = 4 stems). The stem count stated in the file wins;
     * exports that leave it open (-1) are told apart by file name, then by the mode chosen on the screen.
     */
    fun isSixStemModel(statedStems: Long, fileName: String, defaultSix: Boolean): Boolean = when {
        statedStems == 6L -> true
        statedStems == 4L -> false
        statedStems > 0 -> throw IllegalArgumentException("it has $statedStems stems; only 4-stem and 6-stem models work")
        fileName.contains("6s", ignoreCase = true) || fileName.contains("6_stem", ignoreCase = true) ||
            fileName.contains("6stem", ignoreCase = true) -> true
        fileName.contains("htdemucs", ignoreCase = true) -> false
        else -> defaultSix
    }

    /** Float sample (-1..1) to 16-bit. */
    fun toPcm16(v: Float): Int = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
}

/**
 * Blends overlapping model pieces the way Demucs does (triangular weights, then divide by the weight sum),
 * but hands out finished samples as it goes, so a long song never has to sit in memory as floats.
 *
 * Layout of a piece: [stem][channel] each [seg] samples, stem-major (channel index k = stem * 2 + channel).
 */
class OverlapAdd(private val stems: Int, private val seg: Int) {
    private val weight = StemMath.weights(seg)
    private val acc = Array(stems * 2) { FloatArray(seg) }
    private val sum = FloatArray(seg)
    private val outL = FloatArray(seg)
    private val outR = FloatArray(seg)

    /** [piece] holds stems * 2 * seg floats; only the first [valid] samples of each channel are real audio. */
    fun add(piece: FloatArray, valid: Int) {
        for (i in 0 until valid) sum[i] += weight[i]
        for (k in 0 until stems * 2) {
            val a = acc[k]
            val base = k * seg
            for (i in 0 until valid) a[i] += piece[base + i] * weight[i]
        }
    }

    /** Finishes the first [count] samples (sink gets stem, left, right, count), then slides the window on. */
    fun emit(count: Int, sink: (Int, FloatArray, FloatArray, Int) -> Unit) {
        for (s in 0 until stems) {
            val l = acc[s * 2]
            val r = acc[s * 2 + 1]
            for (i in 0 until count) {
                val w = if (sum[i] > 0f) 1f / sum[i] else 0f
                outL[i] = l[i] * w
                outR[i] = r[i] * w
            }
            sink(s, outL, outR, count)
        }
        for (k in 0 until stems * 2) {
            val a = acc[k]
            System.arraycopy(a, count, a, 0, seg - count)
            java.util.Arrays.fill(a, seg - count, seg, 0f)
        }
        System.arraycopy(sum, count, sum, 0, seg - count)
        java.util.Arrays.fill(sum, seg - count, seg, 0f)
    }
}

/** Walks a song in overlapping pieces: load a piece, run the model, blend, hand out the finished samples. */
object StemStream {
    fun pieces(total: Int, stride: Int): Int = if (total <= 0) 0 else (total - 1) / stride + 1

    /**
     * [load] fills 2 * seg floats (left, then right; zero padded past the end of the song).
     * [infer] turns that into stems * 2 * seg floats. [sink] gets finished samples in order.
     * Returns false when cancelled.
     */
    fun run(
        total: Int, seg: Int, stride: Int, stems: Int,
        load: (offset: Int, into: FloatArray) -> Unit,
        infer: (input: FloatArray, output: FloatArray) -> Unit,
        sink: (Int, FloatArray, FloatArray, Int) -> Unit,
        progress: (done: Int, count: Int) -> Unit,
        cancelled: () -> Boolean
    ): Boolean {
        require(stride in 1 until seg) { "overlap must leave a stride smaller than the piece" }
        val count = pieces(total, stride)
        val blend = OverlapAdd(stems, seg)
        val input = FloatArray(2 * seg)
        val output = FloatArray(stems * 2 * seg)
        for (n in 0 until count) {
            if (cancelled()) return false
            val offset = n * stride
            val valid = minOf(seg, total - offset)
            load(offset, input)
            infer(input, output)
            blend.add(output, valid)
            val last = n == count - 1
            blend.emit(if (last) valid else stride, sink)
            progress(n + 1, count)
        }
        return true
    }
}
