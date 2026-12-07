package io.github.kotlinmania.url

private val hexUpper = "0123456789ABCDEF".toCharArray()

/**
 * WHATWG `application/x-www-form-urlencoded` byte serializer (`url::form_urlencoded::byte_serialize`).
 */
public fun byteSerialize(input: ByteArray): String {
    val sb = StringBuilder(input.size)
    for (raw in input) {
        val b = raw.toInt() and 0xFF
        when {
            b == 0x20 -> {
                sb.append('+')
            }
            b == 0x2A ||
                b == 0x2D ||
                b == 0x2E ||
                b in 0x30..0x39 ||
                b in 0x41..0x5A ||
                b == 0x5F ||
                b in 0x61..0x7A -> {
                sb.append(b.toChar())
            }
            else -> {
                sb.append('%')
                sb.append(hexUpper[b ushr 4])
                sb.append(hexUpper[b and 0x0F])
            }
        }
    }
    return sb.toString()
}

/**
 * Convenience overload of [byteSerialize] for UTF-8 strings.
 */
public fun byteSerialize(input: String): String = byteSerialize(input.encodeToByteArray())

/**
 * Parse an `application/x-www-form-urlencoded` byte slice into `(name, value)` pairs.
 */
public fun parseFormUrlencodedBytes(input: ByteArray): List<Pair<String, String>> {
    if (input.isEmpty()) return emptyList()
    val result = ArrayList<Pair<String, String>>()
    var start = 0
    while (start <= input.size) {
        var amp = start
        while (amp < input.size && input[amp] != '&'.code.toByte()) {
            amp++
        }
        if (amp > start) {
            var eq = start
            while (eq < amp && input[eq] != '='.code.toByte()) {
                eq++
            }
            if (eq < amp) {
                val name = decodeFormUrlencodedBytes(input, start, eq)
                val value = decodeFormUrlencodedBytes(input, eq + 1, amp)
                result.add(name to value)
            } else {
                val name = decodeFormUrlencodedBytes(input, start, amp)
                result.add(name to "")
            }
        }
        if (amp == input.size) break
        start = amp + 1
    }
    return result
}

/**
 * WHATWG `application/x-www-form-urlencoded` serializer (`url::form_urlencoded::Serializer`).
 */
public class FormUrlEncodedSerializer(
    private val target: StringBuilder = StringBuilder(),
    private val startPosition: Int = target.length,
) {
    private var encodingOverrideFn: ((String) -> String)? = null

    public fun encodingOverride(new: ((String) -> String)?): FormUrlEncodedSerializer {
        encodingOverrideFn = new
        return this
    }

    public fun appendPair(name: String, value: String): FormUrlEncodedSerializer {
        appendSeparatorIfNeeded()
        target.append(encodeWithOverride(name))
        target.append('=')
        target.append(encodeWithOverride(value))
        return this
    }

    public fun appendKeyOnly(name: String): FormUrlEncodedSerializer {
        appendSeparatorIfNeeded()
        target.append(encodeWithOverride(name))
        return this
    }

    public fun extendPairs(pairs: Iterable<Pair<String, String>>): FormUrlEncodedSerializer {
        for ((k, v) in pairs) {
            appendPair(k, v)
        }
        return this
    }

    public fun extendKeysOnly(keys: Iterable<String>): FormUrlEncodedSerializer {
        for (k in keys) {
            appendKeyOnly(k)
        }
        return this
    }

    public fun clear(): FormUrlEncodedSerializer {
        target.setLength(startPosition)
        return this
    }

    public fun finish(): String = target.toString()

    private fun appendSeparatorIfNeeded() {
        if (target.length > startPosition) {
            target.append('&')
        }
    }

    private fun encodeWithOverride(s: String): String {
        val transformed = encodingOverrideFn?.invoke(s) ?: s
        return byteSerialize(transformed.encodeToByteArray())
    }

    public companion object {
        public fun new(initial: String = ""): FormUrlEncodedSerializer =
            FormUrlEncodedSerializer(StringBuilder(initial), initial.length)
    }
}

internal fun parseFormUrlencoded(query: String): List<Pair<String, String>> =
    parseFormUrlencodedBytes(query.encodeToByteArray())

internal fun encodeFormUrlencoded(s: String): String =
    byteSerialize(s.encodeToByteArray())

internal fun decodeFormUrlencoded(s: String): String {
    val raw = s.encodeToByteArray()
    return decodeFormUrlencodedBytes(raw, 0, raw.size)
}

private fun decodeFormUrlencodedBytes(input: ByteArray, start: Int, end: Int): String {
    if (start >= end) return ""
    val out = ByteArray(end - start)
    var outLen = 0
    var i = start
    while (i < end) {
        val b = input[i].toInt() and 0xFF
        if (b == '+'.code) {
            out[outLen++] = ' '.code.toByte()
            i++
        } else if (b == '%'.code && i + 2 < end) {
            val hi = formHexDigit(input[i + 1].toInt() and 0xFF)
            val lo = formHexDigit(input[i + 2].toInt() and 0xFF)
            if (hi >= 0 && lo >= 0) {
                out[outLen++] = ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                out[outLen++] = input[i++]
            }
        } else {
            out[outLen++] = input[i++]
        }
    }
    return out.decodeToString(0, outLen)
}

private fun formHexDigit(b: Int): Int =
    when (b) {
        in '0'.code..'9'.code -> b - '0'.code
        in 'a'.code..'f'.code -> b - 'a'.code + 10
        in 'A'.code..'F'.code -> b - 'A'.code + 10
        else -> -1
    }
