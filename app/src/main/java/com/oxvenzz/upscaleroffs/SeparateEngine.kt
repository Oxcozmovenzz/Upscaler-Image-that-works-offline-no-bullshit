package com.oxvenzz.upscaleroffs

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.app.ActivityManager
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

    /**
     * Reads what the model states about its input (1, 2, samples) and output (1, stems, 2, samples).
     * Some exports leave every size open; then 7.8 s pieces (343980 samples) and the stem count of the
     * chosen mode are used, and the first result is checked against them while running.
     */
    private fun inspect(session: OrtSession, six: Boolean): ModelInfo {
        fun rank(info: ai.onnxruntime.NodeInfo) = (info.info as? TensorInfo)?.shape?.size ?: 0
        val input = session.inputInfo.entries.firstOrNull { rank(it.value) == 3 } ?: session.inputInfo.entries.first()
        val output = session.outputInfo.entries.firstOrNull { rank(it.value) == 4 } ?: session.outputInfo.entries.first()
        val inShape = (input.value.info as? TensorInfo)?.shape ?: LongArray(0)
        val outShape = (output.value.info as? TensorInfo)?.shape ?: LongArray(0)
        val expected = if (six) 6 else 4
        val stems = if (outShape.size == 4 && outShape[1] > 0) outShape[1].toInt() else expected
        require(stems == expected) { "this model gives $stems stems, but $expected-stem mode is selected" }
        val seg = if (inShape.size == 3 && inShape[2] > 0) inShape[2].toInt() else 343980
        return ModelInfo(stems, seg, input.key, output.key)
    }

    /** Copies a model file from the phone into the app, checks it, and files it as the 4-stem or 6-stem model. */
    fun importModel(context: Context, uri: Uri, defaultSix: Boolean) {
        if (_state.value.busy) return
        update { copy(busy = true, working = false, progress = 0f, eta = "", message = "Copying the model...") }
        CrashLog.stage(context, "copying a model file")
        val dir = File(context.filesDir, "models").apply { mkdirs() }
        val tmp = File(dir, "import.tmp")
        try {
            var total = 0L
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) total = c.getLong(0)
            }
            var fileName = ""
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) fileName = c.getString(0) ?: ""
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
            // Only the header is read (no weights are loaded), so this needs almost no memory
            val shapes = OnnxHeader.outputShapes(tmp)
            val listed = shapes.joinToString("; ") { it.joinToString(",", "[", "]") }.ifEmpty { "none" }
            val shape = shapes.firstOrNull { it.size == 4 }
                ?: throw IllegalArgumentException("this is not a Demucs model. Its outputs: $listed")
            require(shape[2] == 2L || shape[2] < 0) { "this is not a stereo model. Its outputs: $listed" }
            // Some exports leave the stem count open ([-1,-1,-1,-1]); then the file name decides, then the chosen mode
            val six = StemMath.isSixStemModel(shape[1], fileName, defaultSix)
            val stems = if (six) 6 else 4
            val target = modelFile(context, six)
            target.delete()
            check(tmp.renameTo(target)) { "could not store the model" }
            CrashLog.stage(context, "")
            update { copy(busy = false, progress = 0f, message = "$stems-stem model is ready" + (if (fileName.isNotEmpty()) " ($fileName)" else ""), modelsChanged = modelsChanged + 1) }
        } catch (e: Throwable) {
            tmp.delete()
            CrashLog.stage(context, "")
            update { copy(busy = false, progress = 0f, message = "Model not added: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun totalRam(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return info.totalMem
    }

    /**
     * Processor threads for the model. The photo upscaler measures the best thread count once per phone and
     * remembers it; the same number suits this model. Without that measurement all cores are used.
     */
    private fun threadsFor(context: Context, level: Int): Int {
        val counted = try { NativeUpscaler.cpuCores() } catch (_: Throwable) { 0 }
        val cores = if (counted > 0) counted else Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val tuned = prefs.getInt("cpuThreads_v1_${Build.HARDWARE}_$cores", 0)
        val base = if (tuned in 1..cores) tuned else cores
        return if (level >= 2) minOf(base, 4) else base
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
        // Memory level: 0 = ONNX Runtime defaults, 1 = low memory (no allocator arena), 2 = lowest memory.
        // Phones with less than about 6.5 GB start at 1. If the last separation ended without finishing,
        // Android closed the app (almost always for memory), so the level goes up one step and stays there.
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        var tier = prefs.getInt("sepTier", 0)
        var note = ""
        if (prefs.getBoolean("sepRunning", false)) {
            tier = (tier + 1).coerceAtMost(2)
            prefs.edit().putInt("sepTier", tier).commit()
            note = "Android closed the app during the last separation, so lower memory settings are used now. "
        }
        val level = maxOf(tier, if (totalRam(context) < 6_500_000_000L) 1 else 0)
        prefs.edit().putBoolean("sepRunning", true).commit()
        CrashLog.stage(context, "separating: reading the song")
        update { copy(busy = true, working = true, progress = 0f, eta = "", message = note + "Reading the song...", stems = emptyList()) }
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
            update { copy(message = note + "Loading the model...") }
            CrashLog.stage(context, "separating: loading the model")
            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threadsFor(context, level))
                setOptimizationLevel(
                    if (level >= 2) OrtSession.SessionOptions.OptLevel.NO_OPT else OrtSession.SessionOptions.OptLevel.ALL_OPT)
                if (level >= 1) {
                    setCPUArenaAllocator(false)          // hands memory back instead of keeping a big pool
                    setMemoryPatternOptimization(false)
                }
            }
            env.createSession(file.absolutePath, options).use { session ->
                val info = inspect(session, six)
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
                CrashLog.stage(context, "separating: first piece")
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
                                val produced = result.get(0) as OnnxTensor
                                val shape = produced.info.shape
                                require(shape.size == 4 && shape[1] == stems.toLong() && shape[2] == 2L && shape[3] == seg.toLong()) {
                                    "the model returned ${shape.joinToString(",", "[", "]")} instead of [1,$stems,2,$seg]; " +
                                        "import the matching ${stems}-stem model"
                                }
                                val data = produced.floatBuffer
                                data.rewind()
                                data.get(output, 0, stems * 2 * seg)
                            }
                        }
                    },
                    sink = { stem, l, r, count -> writeFrames(outputs[stem], l, r, count, scratch) },
                    progress = { done, count ->
                        val seconds = (SystemClock.elapsedRealtime() - pieceStart) / 1000.0
                        val left = seconds / done * (count - done)
                        CrashLog.stage(context, "separating: piece $done of $count")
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
                val memoryNote = when (level) { 0 -> ""; 1 -> " (low-memory settings)"; else -> " (lowest-memory settings)" }
                update { copy(stems = files, progress = 1f, eta = "", message = note + "Done in $took$memoryNote. Saved to $folder") }
            }
        } catch (e: Throwable) {
            val text = when (e) {
                is OutOfMemoryError -> "Out of memory. Close other apps and try a shorter song."
                else -> e.message ?: e.javaClass.simpleName
            }
            update { copy(message = "Failed: $text") }
        } finally {
            prefs.edit().putBoolean("sepRunning", false).commit()
            CrashLog.stage(context, "")
            outputs.forEach { try { it.close() } catch (_: Throwable) {} }
            if (!finished) created.forEach { try { resolver.delete(it, null, null) } catch (_: Throwable) {} }
            update { copy(busy = false, working = false, eta = "") }
        }
    }
}
