package com.oxvenzz.upscaleroffs

import java.io.File
import java.io.RandomAccessFile

/**
 * Reads the output shape of an ONNX model straight from the file (protobuf), skipping the weights.
 * Checking a model this way needs almost no memory, unlike loading it into ONNX Runtime.
 */
object OnnxHeader {
    private const val NOT_ONNX = "this does not look like an ONNX model file"

    /** Shapes of all graph outputs, in order; -1 marks a size that is not fixed. */
    fun outputShapes(file: File): List<LongArray> {
        val shapes = ArrayList<LongArray>()
        RandomAccessFile(file, "r").use { raf ->
            var graphFound = false
            scan(raf, 0L, raf.length()) { field, start, end ->
                if (field == 7) { // ModelProto.graph
                    graphFound = true
                    scan(raf, start, end) { f, s, e ->
                        if (f == 12) { // GraphProto.output
                            val bytes = ByteArray((e - s).toInt())
                            raf.seek(s)
                            raf.readFully(bytes)
                            shapes.add(shapeOf(bytes))
                        }
                        false
                    }
                    true
                } else false
            }
            require(graphFound) { NOT_ONNX }
        }
        return shapes
    }

    private fun varint(raf: RandomAccessFile): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val b = raf.read()
            require(b >= 0 && shift < 70) { NOT_ONNX }
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
        }
    }

    /** Walks the fields of a message in [from, to). [onMessage] gets length-delimited fields; return true to stop. */
    private fun scan(raf: RandomAccessFile, from: Long, to: Long, onMessage: (Int, Long, Long) -> Boolean) {
        raf.seek(from)
        var pos = from
        while (pos < to) {
            val tag = varint(raf)
            val field = (tag shr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> varint(raf)
                1 -> raf.seek(raf.filePointer + 8)
                5 -> raf.seek(raf.filePointer + 4)
                2 -> {
                    val length = varint(raf)
                    val start = raf.filePointer
                    require(length >= 0 && start + length <= to) { NOT_ONNX }
                    if (onMessage(field, start, start + length)) return
                    raf.seek(start + length)
                }
                else -> throw IllegalArgumentException(NOT_ONNX)
            }
            pos = raf.filePointer
        }
    }

    // ---- small in-memory reader for the (tiny) ValueInfoProto of an output ----

    private fun readVarint(b: ByteArray, at: IntArray): Long {
        var result = 0L
        var shift = 0
        while (true) {
            require(at[0] < b.size && shift < 70) { NOT_ONNX }
            val v = b[at[0]++].toInt() and 0xFF
            result = result or ((v and 0x7F).toLong() shl shift)
            if (v and 0x80 == 0) return result
            shift += 7
        }
    }

    /** Calls [each] with (field, value) for varint fields and (field, start, end) through [sub] for nested ones. */
    private fun fields(b: ByteArray, from: Int, to: Int, each: (field: Int, value: Long, start: Int, end: Int) -> Unit) {
        val at = intArrayOf(from)
        while (at[0] < to) {
            val tag = readVarint(b, at)
            val field = (tag shr 3).toInt()
            when ((tag and 7).toInt()) {
                0 -> each(field, readVarint(b, at), -1, -1)
                1 -> at[0] += 8
                5 -> at[0] += 4
                2 -> {
                    val length = readVarint(b, at).toInt()
                    require(length >= 0 && at[0] + length <= to) { NOT_ONNX }
                    each(field, 0L, at[0], at[0] + length)
                    at[0] += length
                }
                else -> throw IllegalArgumentException(NOT_ONNX)
            }
        }
    }

    /** ValueInfoProto -> type (2) -> tensor_type (1) -> shape (2) -> dim (1) -> dim_value (1). */
    private fun shapeOf(valueInfo: ByteArray): LongArray {
        val dims = ArrayList<Long>()
        fields(valueInfo, 0, valueInfo.size) { f1, _, s1, e1 ->
            if (f1 == 2) fields(valueInfo, s1, e1) { f2, _, s2, e2 ->
                if (f2 == 1) fields(valueInfo, s2, e2) { f3, _, s3, e3 ->
                    if (f3 == 2) fields(valueInfo, s3, e3) { f4, _, s4, e4 ->
                        if (f4 == 1) {
                            var size = -1L
                            fields(valueInfo, s4, e4) { f5, v5, _, _ -> if (f5 == 1) size = v5 }
                            dims.add(size)
                        }
                    }
                }
            }
        }
        return dims.toLongArray()
    }
}
