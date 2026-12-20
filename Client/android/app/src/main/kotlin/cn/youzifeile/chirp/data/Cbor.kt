package cn.youzifeile.chirp.data

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.charset.CharacterCodingException

internal typealias Fields = Map<String, Any?>
internal fun fields(vararg entries: Pair<String, Any?>): Fields = mapOf(*entries)
internal fun Any?.obj(): Fields {
    if (this !is Map<*, *> || keys.any { it !is String }) invalid()
    @Suppress("UNCHECKED_CAST")
    return this as Fields
}
internal fun Any?.array(count: Int? = null): List<Any?> {
    if (this !is List<*> || (count != null && size != count)) invalid()
    return this
}
internal fun Any?.bytes(size: Int? = null): ByteArray {
    if (this !is ByteArray || (size != null && this.size != size)) invalid()
    return this
}
internal fun Any?.str(): String = this as? String ?: invalid()
internal fun Any?.number(): Long = this as? Long ?: invalid()
internal fun Any?.bool(): Boolean = this as? Boolean ?: invalid()
internal fun Fields.text(k: String) = get(k).str()
internal fun Fields.id(k: String) = text(k).also { verify(entryIDPattern.matches(it)) }
internal fun Fields.bin(k: String, size: Int? = null) = get(k).bytes(size)
internal fun Fields.long(k: String) = get(k).number()
internal fun Fields.int(k: String) = long(k).also { verify(it in 0..Int.MAX_VALUE.toLong()) }.toInt()
internal fun Fields.flag(k: String) = get(k).bool()
internal fun Fields.items(k: String) = get(k).array()
internal fun Fields.optionalText(k: String): String? = if (k in this) text(k) else null
internal fun Fields.optionalLong(k: String): Long? = if (k in this) long(k) else null
internal fun Fields.optionalFlag(k: String): Boolean = if (k in this) flag(k) else false

/** The gateway's RFC 8949 deterministic subset. Tagged COSE objects stay opaque. */
internal object Cbor {
    const val LIMIT = 257 * 1024
    private val order = Comparator<ByteArray> { a, b ->
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 255) - (b[i].toInt() and 255)
            if (d != 0) return@Comparator d
        }
        a.size - b.size
    }
    fun encode(value: Any?, maximum: Int = LIMIT, sizeError: String = "INVALID_RESPONSE"): ByteArray {
        verify(maximum in 1..LIMIT)
        val out = object : ByteArrayOutputStream() {
            fun erase() { buf.fill(0) }
        }
        fun head(major: Int, n: Long) {
            verify(n >= 0)
            val tag = when {
                n < 24 -> n.toInt()
                n <= 255 -> 24
                n <= 65535 -> 25
                n <= 0xffff_ffffL -> 26
                else -> 27
            }
            out.write((major shl 5) or tag)
            if (tag >= 24) for (i in (1 shl (tag - 24)) - 1 downTo 0) out.write((n ushr (8 * i)).toInt())
        }
        fun put(v: Any?, depth: Int) {
            verify(depth <= 16)
            when (v) {
                null -> out.write(0xf6)
                is Boolean -> out.write(if (v) 0xf5 else 0xf4)
                is Int -> head(0, v.toLong())
                is Long -> head(0, v)
                is String -> v.utf8().using { b ->
                    head(3, b.size.toLong())
                    out.write(b)
                }
                is ByteArray -> { head(2, v.size.toLong()); out.write(v) }
                is List<*> -> {
                    verify(v.size <= 32768)
                    head(4, v.size.toLong())
                    v.forEach { put(it, depth + 1) }
                }
                is Map<*, *> -> {
                    verify(v.size <= 32)
                    head(5, v.size.toLong())
                    v.entries.map { encode(it.key.str()) to it.value }.sortedWith { a, b -> order.compare(a.first, b.first) }
                        .forEach { (key, item) -> out.write(key); put(item, depth + 1) }
                }
                else -> invalid()
            }
            verify(out.size() <= maximum, sizeError)
        }
        return try { put(value, 0); out.toByteArray() } finally { out.erase() }
    }

    fun decode(wire: ByteArray, allowUInt64: Boolean = false): Any? {
        verify(wire.size in 1..LIMIT)
        val source = wire.inputStream()
        // A fully received HTTP body cannot encounter a transport interruption.
        // Preserve EOFException only for a live, unbounded event stream.
        val value = try { read(source, allowUInt64 = allowUInt64) } catch (_: EOFException) { invalid() }
        verify(source.read() == -1)
        return value
    }

    // A finite sequence shares one budget. Header bytes count even on a truncated item.
    class Budget(val item: Int = LIMIT, total: Int = LIMIT, val array: Int = 32768,
                 val error: String = "INVALID_RESPONSE") {
        init { require(item in 1..LIMIT && total > 0 && array in 1..32768) }
        var remaining = total
            private set
        fun consume(bytes: Int) { remaining -= bytes }
    }

    // Exactly one object, even when frames end inside a length, UTF-8 scalar or map key.
    fun read(input: InputStream, budget: Budget = Budget(), allowUInt64: Boolean = false): Any? {
        var left = minOf(budget.item, budget.remaining)
        var nodes = 65536
        fun one(): Int {
            verify(--left >= 0, budget.error)
            val byte = input.read()
            if (byte < 0) throw EOFException()
            budget.consume(1)
            return byte
        }
        fun take(n: Int): ByteArray {
            left -= n
            val result = ByteArray(n)
            var offset = 0
            while (offset < n) {
                val bytes = input.read(result, offset, n - offset)
                if (bytes <= 0) throw EOFException()
                budget.consume(bytes)
                offset += bytes
            }
            return result
        }
        fun value(depth: Int): Any? {
            verify(depth <= 16 && --nodes >= 0)
            val initial = one()
            val major = initial ushr 5
            val tag = initial and 31
            if (major == 7) return when (tag) { 20 -> false; 21 -> true; 22 -> null; else -> invalid() }
            verify((major == 0 || major in 2..5) && tag <= 27)
            var length = tag.toLong()
            if (tag >= 24) {
                val width = 1 shl (tag - 24)
                length = 0
                repeat(width) { length = (length shl 8) or one().toLong() }
                // TRUST_VIEW high-water marks can use all 64 bits. Keep ordinary HTTP numbers signed-range.
                if (major == 0 && length < 0 && allowUInt64) return length.toULong()
                if (major != 0 && length < 0) invalid(budget.error)
                verify(length >= if (width == 1) 24L else 1L shl (4 * width))
            }
            if (major == 0) return length
            // Even the smallest array element or map entry needs at least one byte.
            verify(length <= left, budget.error)
            val n = length.toInt()
            return when (major) {
                2 -> take(n)
                3 -> take(n).using { bytes ->
                    try { bytes.textUtf8() } catch (_: CharacterCodingException) { invalid() }
                }
                4 -> {
                    verify(n <= budget.array, budget.error)
                    verify(n <= nodes)
                    List(n) { value(depth + 1) }
                }
                else -> {
                    verify(n <= 32)
                    verify(n * 2 <= left, budget.error)
                    val result = linkedMapOf<String, Any?>()
                    var previous = byteArrayOf()
                    repeat(n) {
                        val key = value(depth + 1).str()
                        val encoded = encode(key)
                        verify(order.compare(previous, encoded) < 0 && key !in result)
                        previous = encoded
                        result[key] = value(depth + 1)
                    }
                    result
                }
            }
        }
        return value(0)
    }
}
