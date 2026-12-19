package app.dash.home.auto

import java.io.ByteArrayOutputStream

/**
 * Just enough protocol-buffer encoding for Android Auto's messages: varints, booleans, strings, bytes and
 * nested messages, written and read by field number. Field numbers come from Open Headunit's .proto files.
 */
class ProtoWriter {
    private val out = ByteArrayOutputStream()

    private fun raw(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    private fun tag(field: Int, wire: Int) = raw(((field shl 3) or wire).toLong())

    /** An int32/int64/uint/enum field. Negative ints are sign-extended to ten bytes, as protobuf does. */
    fun int(field: Int, value: Long): ProtoWriter { tag(field, 0); raw(value); return this }
    fun int(field: Int, value: Int): ProtoWriter = int(field, value.toLong())
    fun bool(field: Int, value: Boolean): ProtoWriter = int(field, if (value) 1L else 0L)

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        tag(field, 2); raw(value.size.toLong()); out.write(value); return this
    }

    fun string(field: Int, value: String): ProtoWriter = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun message(field: Int, value: ProtoWriter): ProtoWriter = bytes(field, value.toByteArray())

    fun float(field: Int, value: Float): ProtoWriter {
        tag(field, 5)
        val bits = java.lang.Float.floatToIntBits(value)
        for (i in 0 until 4) out.write(bits ushr (8 * i) and 0xFF)
        return this
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

fun proto(block: ProtoWriter.() -> Unit): ProtoWriter = ProtoWriter().apply(block)

/** The fields of one message, by number. Varints as Long, length-delimited as ByteArray, fixed as Long bits. */
class ProtoFields(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
    private val fields = HashMap<Int, MutableList<Any>>()

    init {
        var p = offset
        val end = offset + length
        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (p < end) {
                val b = bytes[p++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
                if (shift > 63) break
            }
            throw IllegalArgumentException("bad varint")
        }
        while (p < end) {
            val key = varint()
            val field = (key ushr 3).toInt()
            val value: Any = when ((key and 7).toInt()) {
                0 -> varint()
                1 -> { var v = 0L; for (i in 0 until 8) v = v or ((bytes[p + i].toLong() and 0xFF) shl (8 * i)); p += 8; v }
                2 -> { val n = varint().toInt(); val b = bytes.copyOfRange(p, p + n); p += n; b }
                5 -> { var v = 0L; for (i in 0 until 4) v = v or ((bytes[p + i].toLong() and 0xFF) shl (8 * i)); p += 4; v }
                else -> throw IllegalArgumentException("wire type ${key and 7}")
            }
            fields.getOrPut(field) { ArrayList() }.add(value)
        }
    }

    fun has(field: Int) = fields.containsKey(field)
    fun long(field: Int, default: Long = 0L): Long = fields[field]?.firstOrNull() as? Long ?: default
    fun int(field: Int, default: Int = 0): Int = (fields[field]?.firstOrNull() as? Long)?.toInt() ?: default
    fun bool(field: Int): Boolean = long(field) != 0L
    fun bytes(field: Int): ByteArray? = fields[field]?.firstOrNull() as? ByteArray
    fun string(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun message(field: Int): ProtoFields? = bytes(field)?.let { ProtoFields(it) }
    fun messages(field: Int): List<ProtoFields> = fields[field].orEmpty().mapNotNull { (it as? ByteArray)?.let { b -> ProtoFields(b) } }
    fun ints(field: Int): List<Int> = fields[field].orEmpty().mapNotNull { (it as? Long)?.toInt() }
}
