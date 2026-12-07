package org.openclips.app.proto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal proto2 wire codec. Port of openclips/pb.py (MIT). Varints/fixed values are Long, bytes are ByteArray. */
object Pb {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_BYTES = 2
    const val WIRE_FIXED32 = 5

    fun varint(n: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = n
        while (true) {
            val b = (v and 0x7F).toInt()
            v = v ushr 7
            if (v != 0L) out.write(b or 0x80) else { out.write(b); return out.toByteArray() }
        }
    }

    fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
    fun uint(field: Int, value: Long) = tag(field, WIRE_VARINT) + varint(value)
    fun bool(field: Int, value: Boolean) = uint(field, if (value) 1 else 0)
    fun fixed64(field: Int, value: Long) =
        tag(field, WIRE_FIXED64) + ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
    fun bytes(field: Int, data: ByteArray) = tag(field, WIRE_BYTES) + varint(data.size.toLong()) + data
    fun bytes(field: Int, data: String) = bytes(field, data.toByteArray(Charsets.UTF_8))
    fun packedVarints(field: Int, values: List<Long>): ByteArray {
        val o = ByteArrayOutputStream(); values.forEach { o.write(varint(it)) }
        return bytes(field, o.toByteArray())
    }

    /** Returns (value, newPos). */
    fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var value = 0L; var shift = 0; var pos = start
        while (true) {
            if (pos >= data.size) throw IllegalArgumentException("truncated varint")
            val b = data[pos].toInt() and 0xFF
            pos++
            value = value or ((b and 0x7F).toLong() shl shift)
            shift += 7
            if (b and 0x80 == 0) return value to pos
            if (shift > 70) throw IllegalArgumentException("varint too long")
        }
    }

    fun parsePackedVarints(data: ByteArray): List<Long> {
        val out = ArrayList<Long>(); var pos = 0
        while (pos < data.size) { val (v, p) = readVarint(data, pos); out.add(v); pos = p }
        return out
    }

    /** `{field: [values...]}` in wire order. Throws IllegalArgumentException on bad input. */
    fun parse(data: ByteArray): Map<Int, List<Any>> {
        val fields = LinkedHashMap<Int, MutableList<Any>>()
        var pos = 0
        val n = data.size
        while (pos < n) {
            val (tagV, p) = readVarint(data, pos); pos = p
            val field = (tagV ushr 3).toInt(); val wire = (tagV and 7).toInt()
            if (field == 0) throw IllegalArgumentException("field number 0")
            val v: Any = when (wire) {
                WIRE_VARINT -> { val (x, q) = readVarint(data, pos); pos = q; x }
                WIRE_BYTES -> {
                    val (ln, q) = readVarint(data, pos); pos = q
                    if (ln < 0 || pos + ln > n) throw IllegalArgumentException("truncated bytes field $field")
                    val b = data.copyOfRange(pos, pos + ln.toInt()); pos += ln.toInt(); b
                }
                WIRE_FIXED32 -> {
                    if (pos + 4 > n) throw IllegalArgumentException("truncated fixed32 field $field")
                    val x = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    pos += 4; x
                }
                WIRE_FIXED64 -> {
                    if (pos + 8 > n) throw IllegalArgumentException("truncated fixed64 field $field")
                    val x = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long
                    pos += 8; x
                }
                else -> throw IllegalArgumentException("unsupported wire type $wire for field $field")
            }
            fields.getOrPut(field) { ArrayList() }.add(v)
        }
        return fields
    }

    fun first(f: Map<Int, List<Any>>, field: Int): Any? = f[field]?.firstOrNull()
    fun firstLong(f: Map<Int, List<Any>>, field: Int): Long? = f[field]?.firstOrNull { it is Long } as Long?
    fun firstBytes(f: Map<Int, List<Any>>, field: Int): ByteArray =
        (f[field]?.firstOrNull { it is ByteArray } as ByteArray?) ?: ByteArray(0)
}
