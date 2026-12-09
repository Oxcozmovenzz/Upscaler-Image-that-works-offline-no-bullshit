package com.oxvenzz.upscaleroffs

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class StemFile(val name: String, val uri: Uri)

data class SeparateState(
    val songName: String = "",
    val songSeconds: Int = 0,
    val busy: Boolean = false,
    val working: Boolean = false, // true while the model is running
    val progress: Float = 0f,
    val eta: String = "",
    val message: String? = null,
    val stems: List<StemFile> = emptyList(),
    val modelsChanged: Int = 0     // goes up when a model file was added, so the screen refreshes
)

/** Splits a song into stems with a Demucs model (ONNX Runtime, on the processor). */
object SeparateEngine {
    private val _state = MutableStateFlow(SeparateState())
    val state = _state.asStateFlow()

    @Volatile private var cancelled = false
    private var songUri: Uri? = null

    private val NAMES_4 = listOf("drums", "bass", "other", "vocals")
    private val NAMES_6 = listOf("drums", "bass", "other", "vocals", "guitar", "piano")
    /** The order the stems are shown in. */
    private val SHOW_ORDER = listOf("vocals", "drums", "bass", "guitar", "piano", "other")

    private fun update(change: SeparateState.() -> SeparateState) {
        synchronized(this) { _state.value = _state.value.change() }
    }

    fun cancel() { cancelled = true }

    fun modelFile(context: Context, six: Boolean): File =
        File(File(context.filesDir, "models"), if (six) "htdemucs_6s.onnx" else "htdemucs_4s.onnx")

    fun hasModel(context: Context, six: Boolean): Boolean = modelFile(context, six).length() > 20_000_000L

    fun hasSong(): Boolean = songUri != null

    private fun etaText(seconds: Double): String = when {
        seconds < 90 -> "~${seconds.toInt().coerceAtLeast(1)} s left"
        else -> "~${(seconds / 60).toInt() + 1} min left"
    }

    fun pick(context: Context, uri: Uri) {
        if (_state.value.busy) return
        var name = "song"
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        } catch (_: Throwable) {}
        var seconds = 0
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            seconds = ((retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt()
        } catch (_: Throwable) {
        } finally {
            retriever.release()
        }
        songUri = uri
        val changed = _state.value.modelsChanged
        update { SeparateState(songName = name.substringBeforeLast('.'), songSeconds = seconds, modelsChanged = changed) }
    }

    private class ModelInfo(val stems: Int, val seg: Int, val input: String, val output: String)

    /** Reads the shape of the model: input (1, 2, samples), output (1, stems, 2, samples). */
    private fun inspect(session: OrtSession): ModelInfo {
        val input = session.inputInfo.entries.first()
        val output = session.outputInfo.entries.first()
        val inShape = (input.value.info as TensorInfo).shape
        val outShape = (output.value.info as TensorInfo).shape
        require(inShape.size == 3 && outShape.size == 4 && outShape[2] == 2L) { "this is not a Demucs stereo model" }
        require(outShape[1] > 0) { "the number of stems is not fixed in this model" }
        val seg = if (inShape[2] > 0) inShape[2].toInt() else 343980
        return ModelInfo(outShape[1].toInt(), seg, input.key, output.key)
    }

    /** Copies a model file from the phone into the app, checks it, and files it as the 4-stem or 6-stem model. */
    fun importModel(context: Context, uri: Uri) {
        if (_state.value.busy) return
        update { copy(busy = true, working = false, progress = 0f, eta = "", message = "Copying the model...") }
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val tmp = File(dir, "import.tmp")
        try {
            var total = 0L
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) total = c.getLong(0)
            }
            var copied = 0L
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "could not open the file" }
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(1 shl 20)
                    var lastUi = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        copied += n
                        val now = SystemClock.elapsedRealtime()
                        if (total > 0 && now - lastUi > 400) {
                            lastUi = now
                            val share = copied.toFloat() / total
                            update { copy(progress = share) }
                        }
                    }
                }
            }
            check(copied > 20_000_000L) { "that file is too small to be a Demucs model" }
            update { copy(progress = 1f, message = "Checking the model...") }
            val probe = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(2)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            }
            val stems = OrtEnvironment.getEnvironment().createSession(tmp.absolutePath, probe).use { inspect(it).stems }
            require(stems == 4 || stems == 6) { "it has $stems stems; only 4-stem and 6-stem models work" }
            val target = modelFile(context, stems == 6)
            target.delete()
            check(tmp.renameTo(target)) { "could not store the model" }
            update { copy(busy = false, progress = 0f, message = "$stems-stem model is ready", modelsChanged = modelsChanged + 1) }
        } catch (e: Throwable) {
            tmp.delete()
            update { copy(busy = false, progress = 0f, message = "Model not added: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun safeName(name: String): String {
        val cleaned = name.map { if (it.isLetterOrDigit() || it == ' ' || it == '.' || it == '_' || it == '-') it else ' ' }
            .joinToString("").trim().replace(Regex(" +"), " ")
        return cleaned.take(60).trim().ifEmpty { "song" }
    }

    private fun writeFrames(out: OutputStream, l: FloatArray, r: FloatArray, count: Int, scratch: ByteArray) {
        var i = 0
        while (i < count) {
            val n = minOf(count - i, scratch.size / 4)
            var p = 0
            for (j in 0 until n) {
                val a = StemMath.toPcm16(l[i + j])
                val b = StemMath.toPcm16(r[i + j])
                scratch[p++] = a.toByte()
                scratch[p++] = (a shr 8).toByte()
                scratch[p++] = b.toByte()
                scratch[p++] = (b shr 8).toByte()
            }
            out.write(scratch, 0, p)
            i += n
        }
    }

    /** Splits the chosen song. [best] blends the pieces with 25% overlap (cleaner joins); otherwise 10% (quicker). */
    fun run(context: Context, six: Boolean, best: Boolean) {
        val uri = songUri ?: return
        if (_state.value.busy) return
        val file = modelFile(context, six)
        if (!hasModel(context, six)) {
            update { copy(message = "Add the ${if (six) 6 else 4}-stem model first (Import model)") }
            return
        }
        cancelled = false
        update { copy(busy = true, working = true, progress = 0f, eta = "", message = "Reading the song...", stems = emptyList()) }
        val resolver = context.contentResolver
        val created = ArrayList<Uri>()
        val outputs = ArrayList<OutputStream>()
        var finished = false
        val started = SystemClock.elapsedRealtime()
        try {
            val pcm = AudioDecoder.decode(context, uri, { }, { cancelled })
            if (pcm == null) {
                update { copy(message = "Cancelled") }
                return
            }
            update { copy(message = "Loading the model...") }
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            env.createSession(file.absolutePath, options).use { session ->
                val info = inspect(session)
                val seg = info.seg
                val stems = info.stems
                val names = if (stems == 6) NAMES_6 else NAMES_4
                require(names.size == stems) { "unexpected number of stems: $stems" }
                val total = pcm.frames
                val stride = (seg * (if (best) 0.75 else 0.90)).toInt()

                // one WAV file per stem, written as the separation goes
                val title = safeName(_state.value.songName)
                val folder = "Music/Oxmo/$title"
                for (name in names) {
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, "$title - $name.wav")
                        put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                        put(MediaStore.Audio.Media.RELATIVE_PATH, folder)
                        if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val target = requireNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)) { "could not create a file in Music" }
                    created.add(target)
                    val stream = requireNotNull(resolver.openOutputStream(target)) { "could not write to Music" }
                    outputs.add(stream)
                    stream.write(StemMath.wavHeader(total.toLong(), 2, StemMath.RATE))
                }

                val inBuffer = ByteBuffer.allocateDirect(2 * seg * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val scratch = ByteArray(1 shl 16)
                val pieceStart = SystemClock.elapsedRealtime()
                update { copy(message = null, progress = 0f) }
                val completed = StemStream.run(
                    total = total, seg = seg, stride = stride, stems = stems,
                    load = { offset, into ->
                        for (i in 0 until seg) {
                            val at = offset + i
                            if (at < total) {
                                into[i] = pcm.left[at] / 32768f
                                into[seg + i] = pcm.right[at] / 32768f
                            } else {
                                into[i] = 0f
                                into[seg + i] = 0f
                            }
                        }
                    },
                    infer = { input, output ->
                        inBuffer.rewind()
                        inBuffer.put(input)
                        inBuffer.rewind()
                        OnnxTensor.createTensor(env, inBuffer, longArrayOf(1, 2, seg.toLong())).use { tensor ->
                            session.run(mapOf(info.input to tensor)).use { result ->
                                val data = (result.get(0) as OnnxTensor).floatBuffer
                                data.rewind()
                                data.get(output, 0, stems * 2 * seg)
                            }
                        }
                    },
                    sink = { stem, l, r, count -> writeFrames(outputs[stem], l, r, count, scratch) },
                    progress = { done, count ->
                        val seconds = (SystemClock.elapsedRealtime() - pieceStart) / 1000.0
                        val left = seconds / done * (count - done)
                        update { copy(progress = done.toFloat() / count, eta = etaText(left)) }
                    },
                    cancelled = { cancelled }
                )
                if (!completed) {
                    update { copy(message = "Cancelled") }
                    return
                }
                outputs.forEach { it.close() }
                outputs.clear()
                if (Build.VERSION.SDK_INT >= 29) {
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    created.forEach { resolver.update(it, done, null, null) }
                }
                finished = true
                val files = names.indices.map { StemFile(names[it], created[it]) }
                    .sortedBy { SHOW_ORDER.indexOf(it.name) }
                val seconds = (SystemClock.elapsedRealtime() - started) / 1000
                val took = if (seconds < 90) "$seconds s" else "${seconds / 60} min ${seconds % 60} s"
                update { copy(stems = files, progress = 1f, eta = "", message = "Done in $took. Saved to $folder") }
            }
        } catch (e: Throwable) {
            val text = when (e) {
                is OutOfMemoryError -> "Out of memory. Close other apps and try a shorter song."
                else -> e.message ?: e.javaClass.simpleName
            }
            update { copy(message = "Failed: $text") }
        } finally {
            outputs.forEach { try { it.close() } catch (_: Throwable) {} }
            if (!finished) created.forEach { try { resolver.delete(it, null, null) } catch (_: Throwable) {} }
            update { copy(busy = false, working = false, eta = "") }
        }
    }
}
