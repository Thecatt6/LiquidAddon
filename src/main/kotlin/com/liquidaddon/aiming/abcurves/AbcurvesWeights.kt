package com.liquidaddon.aiming.abcurves

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reader for the small self-describing weight container used to ship ABCurves' learned motor
 * inside the add-on. The format is a flat little-endian blob:
 *
 *     int32 magic = 0x41424357 ('ABCW')
 *     int32 version = 1
 *     int32 count
 *     count × { int32 nameLen, utf8 name, int32 ndim, int32[ndim] dims, int32 dtype, raw data }
 *
 * dtype: 0 = float32, 1 = float64, 2 = int32, 3 = int64, 4 = bool (uint8). Arrays are row-major (C order), exactly as
 * NumPy writes them, so a `[out, in]` weight matrix is laid out `out` rows of `in` values.
 *
 * The weights themselves are ABCurves' `models/continuous/weights.npz` motor tensors, redistributed
 * under ABCurves' MIT license with the dataset attribution carried in [ContinuousMotor]. They are
 * the unchanged float32 learned parameters; this reader does not alter them.
 */
class AbcurvesWeights private constructor(
    private val arrays: Map<String, Any>,
    private val dims: Map<String, IntArray>,
) {
    fun names(): Set<String> = arrays.keys
    fun dims(name: String): IntArray = dims.getValue(name)

    fun f32(name: String): FloatArray = arrays.getValue(name) as FloatArray
    fun f64(name: String): DoubleArray = arrays.getValue(name) as DoubleArray
    fun i32(name: String): IntArray = arrays.getValue(name) as IntArray
    fun i64(name: String): LongArray = arrays.getValue(name) as LongArray
    fun bool(name: String): BooleanArray = arrays.getValue(name) as BooleanArray

    /** Total number of scalar values across every array (a sanity check on the load). */
    fun valueCount(): Int = arrays.values.sumOf {
        when (it) {
            is FloatArray -> it.size
            is DoubleArray -> it.size
            is IntArray -> it.size
            is LongArray -> it.size
            is BooleanArray -> it.size
            else -> 0
        }
    }

    companion object {
        private const val MAGIC = 0x41424357
        private const val VERSION = 1

        fun read(input: InputStream): AbcurvesWeights = read(input.readBytes())

        fun read(bytes: ByteArray): AbcurvesWeights {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.int
            require(magic == MAGIC) { "bad magic 0x${magic.toString(16)}, expected 0x41424357" }
            val version = bb.int
            require(version == VERSION) { "unsupported container version $version" }
            val count = bb.int
            val arrays = HashMap<String, Any>(count)
            val dims = HashMap<String, IntArray>(count)
            repeat(count) {
                val nameLen = bb.int
                val nameBytes = ByteArray(nameLen)
                bb.get(nameBytes)
                val name = String(nameBytes, Charsets.UTF_8)
                val ndim = bb.int
                val shape = IntArray(ndim) { bb.int }
                val n = shape.fold(1) { a, b -> a * b }
                val dtype = bb.int
                val data: Any = when (dtype) {
                    0 -> FloatArray(n) { bb.float }
                    1 -> DoubleArray(n) { bb.double }
                    2 -> IntArray(n) { bb.int }
                    3 -> LongArray(n) { bb.long }
                    4 -> BooleanArray(n) { bb.get().toInt() != 0 }
                    else -> throw IllegalArgumentException("unknown dtype $dtype for $name")
                }
                arrays[name] = data
                dims[name] = shape
            }
            require(bb.remaining() == 0) { "trailing bytes in weight container" }
            return AbcurvesWeights(arrays, dims)
        }
    }
}
