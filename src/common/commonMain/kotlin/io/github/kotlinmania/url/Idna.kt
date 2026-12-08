package io.github.kotlinmania.url

internal object Idna {
    private const val BASE = 36
    private const val TMIN = 1
    private const val TMAX = 26
    private const val SKEW = 38
    private const val DAMP = 700
    private const val INITIAL_BIAS = 72
    private const val INITIAL_N = 0x80

    fun domainToAscii(input: String): String? {
        val percentDecodedBytes = percentDecodeRaw(input)
        val decodedString = decodeUtf8Strict(percentDecodedBytes) ?: return null
        val mapped = mapAndNormalize(decodedString) ?: return null
        val labels = mapped.split('.')
        val asciiLabels = ArrayList<String>(labels.size)
        for (label in labels) {
            if (label.isEmpty()) {
                asciiLabels.add("")
                continue
            }
            if (label.startsWith("xn--")) {
                val punyBody = label.substring(4)
                if (punyBody.isEmpty()) return null
                for (ch in punyBody) {
                    if (ch !in 'a'..'z' && ch !in '0'..'9' && ch != '-') return null
                }
                val decodedScalars = punycodeDecode(punyBody) ?: return null
                if (decodedScalars.isEmpty()) return null
                if (decodedScalars.all { it < 0x80 }) return null
                val uLabel = codePointsToString(decodedScalars)
                val remapped = mapAndNormalize(uLabel) ?: return null
                if (remapped != uLabel) return null
                if (!isValidNonAsciiLabel(decodedScalars)) return null
                val reencoded = punycodeEncode(decodedScalars) ?: return null
                if (reencoded != punyBody) return null
                asciiLabels.add("xn--$reencoded")
            } else if (hasNonAscii(label)) {
                val scalars = stringToCodePoints(label) ?: return null
                if (!isValidNonAsciiLabel(scalars)) return null
                val encoded = punycodeEncode(scalars) ?: return null
                asciiLabels.add("xn--$encoded")
            } else {
                for (ch in label) {
                    if (isUrlDeniedAscii(ch.code)) return null
                }
                asciiLabels.add(label)
            }
        }
        return asciiLabels.joinToString(".")
    }

    fun domainToUnicode(domain: String): String {
        val mapped = mapAndNormalize(domain) ?: return domain
        val labels = mapped.split('.')
        val out = ArrayList<String>(labels.size)
        for (label in labels) {
            if (label.startsWith("xn--") && label.length > 4) {
                val punyBody = label.substring(4)
                val decoded = punycodeDecode(punyBody)
                if (decoded != null && decoded.any { it >= 0x80 } && isValidNonAsciiLabel(decoded)) {
                    val reencoded = punycodeEncode(decoded)
                    if (reencoded == punyBody) {
                        out.add(codePointsToString(decoded))
                        continue
                    }
                }
            }
            out.add(label)
        }
        return out.joinToString(".")
    }

    private fun hasNonAscii(s: String): Boolean {
        for (c in s) {
            if (c.code >= 0x80) return true
        }
        return false
    }

    private fun isValidNonAsciiLabel(scalars: IntArray): Boolean {
        if (scalars.isEmpty()) return false
        if (scalars[0] == '-'.code || scalars[scalars.size - 1] == '-'.code) return false
        if (scalars.size >= 4 && scalars[2] == '-'.code && scalars[3] == '-'.code) return false
        if (isCombiningMark(scalars[0])) return false
        for (cp in scalars) {
            if (cp == '.'.code || isDisallowedCodePoint(cp)) return false
            if (cp < 0x80 && isUrlDeniedAscii(cp)) return false
        }
        return true
    }

    private fun percentDecodeRaw(input: String): ByteArray {
        val raw = input.encodeToByteArray()
        val out = ByteArray(raw.size)
        var outLen = 0
        var i = 0
        while (i < raw.size) {
            val b = raw[i].toInt() and 0xFF
            if (b == '%'.code && i + 2 < raw.size) {
                val hi = hexDigitValue(raw[i + 1].toInt() and 0xFF)
                val lo = hexDigitValue(raw[i + 2].toInt() and 0xFF)
                if (hi >= 0 && lo >= 0) {
                    out[outLen++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            out[outLen++] = raw[i]
            i++
        }
        return if (outLen == raw.size) out else out.copyOf(outLen)
    }

    private fun hexDigitValue(byte: Int): Int =
        when (byte) {
            in '0'.code..'9'.code -> byte - '0'.code
            in 'a'.code..'f'.code -> byte - 'a'.code + 10
            in 'A'.code..'F'.code -> byte - 'A'.code + 10
            else -> -1
        }

    private fun mapAndNormalize(input: String): String? {
        val scalars = stringToCodePoints(input) ?: return null
        val mapped = ArrayList<Int>(scalars.size)
        for (cp in scalars) {
            if (isIgnoredCodePoint(cp)) continue
            if (isDisallowedCodePoint(cp)) return null
            val mappedSeq = mapCodePoint(cp)
            for (m in mappedSeq) {
                if (isDisallowedCodePoint(m)) return null
                if (m < 0x80 && isUrlDeniedAscii(m)) return null
                mapped.add(m)
            }
        }
        val normalized = composeNfc(mapped)
        return codePointsToString(normalized)
    }

    private fun isIgnoredCodePoint(cp: Int): Boolean =
        cp == 0x00AD ||
            cp == 0x034F ||
            cp == 0x1806 ||
            cp in 0x180B..0x180D ||
            cp == 0x180F ||
            cp == 0x200B ||
            cp == 0x2060 ||
            cp in 0xFE00..0xFE0F ||
            cp == 0xFEFF ||
            cp in 0xE0100..0xE01EF

    private fun isUrlDeniedAscii(cp: Int): Boolean =
        cp <= 0x20 ||
            cp == 0x7F ||
            cp == '#'.code ||
            cp == '%'.code ||
            cp == '/'.code ||
            cp == ':'.code ||
            cp == '<'.code ||
            cp == '>'.code ||
            cp == '?'.code ||
            cp == '@'.code ||
            cp == '['.code ||
            cp == '\\'.code ||
            cp == ']'.code ||
            cp == '^'.code ||
            cp == '|'.code

    private fun isDisallowedCodePoint(cp: Int): Boolean =
        cp < 0 ||
            cp > 0x10FFFF ||
            cp in 0x0000..0x001F ||
            cp in 0x007F..0x009F ||
            cp == 0x00A0 ||
            cp == 0x061C ||
            cp == 0x1680 ||
            cp in 0x2000..0x200A ||
            cp in 0x200E..0x200F ||
            cp in 0x2028..0x202E ||
            cp == 0x202F ||
            cp == 0x205F ||
            cp in 0x2061..0x206F ||
            cp in 0x2FF0..0x2FFB ||
            cp == 0x3000 ||
            cp in 0xD800..0xDFFF ||
            cp in 0xE000..0xF8FF ||
            cp in 0xFDD0..0xFDEF ||
            cp in 0xFFF9..0xFFFD ||
            (cp and 0xFFFE) == 0xFFFE ||
            cp in 0x1D173..0x1D17A ||
            cp in 0xE0000..0xE007F ||
            cp in 0xF0000..0xFFFFD ||
            cp in 0x100000..0x10FFFD

    private fun isCombiningMark(cp: Int): Boolean =
        cp in 0x0300..0x036F ||
            cp in 0x0483..0x0489 ||
            cp in 0x0591..0x05BD ||
            cp in 0x064B..0x065F ||
            cp in 0x1AB0..0x1AFF ||
            cp in 0x1DC0..0x1DFF ||
            cp in 0x20D0..0x20FF ||
            cp in 0xFE20..0xFE2F

    private fun mapCodePoint(cp: Int): IntArray {
        if (cp == 0x3002 || cp == 0xFF0E || cp == 0xFF61) {
            return intArrayOf('.'.code)
        }
        if (cp in 'A'.code..'Z'.code) {
            return intArrayOf(cp + 0x20)
        }
        if (cp in 0xFF01..0xFF5E) {
            val ascii = cp - 0xFEE0
            val folded = if (ascii in 'A'.code..'Z'.code) ascii + 0x20 else ascii
            return intArrayOf(folded)
        }
        if (cp == 0x00DF || cp == 0x03C2 || cp == 0x200C || cp == 0x200D) {
            return intArrayOf(cp)
        }
        if (cp in 0x1D400..0x1D7FF) {
            val mathMapped = mapMathematicalAlphanumeric(cp)
            if (mathMapped != -1) return intArrayOf(mathMapped)
        }
        if (cp == 0x210E) return intArrayOf('h'.code)
        if (cp == 0x212A) return intArrayOf('k'.code)
        if (cp == 0x212B) return intArrayOf(0x00E5)
        if (cp < 0x10000) {
            val lowered = cp.toChar().lowercase()
            val out = stringToCodePoints(lowered)
            if (out != null) return out
        }
        return intArrayOf(cp)
    }

    private fun mapMathematicalAlphanumeric(cp: Int): Int =
        when (cp) {
            // Bold A-Z, a-z
            in 0x1D400..0x1D419 -> 'a'.code + (cp - 0x1D400)
            in 0x1D41A..0x1D433 -> 'a'.code + (cp - 0x1D41A)
            // Italic A-Z, a-z (0x1D455 is unassigned -> U+210E)
            in 0x1D434..0x1D44D -> 'a'.code + (cp - 0x1D434)
            in 0x1D44E..0x1D454 -> 'a'.code + (cp - 0x1D44E)
            in 0x1D456..0x1D467 -> 'a'.code + (cp - 0x1D44E)
            // Bold Italic A-Z, a-z
            in 0x1D468..0x1D481 -> 'a'.code + (cp - 0x1D468)
            in 0x1D482..0x1D49B -> 'a'.code + (cp - 0x1D482)
            // Bold Script A-Z, a-z
            in 0x1D4D0..0x1D4E9 -> 'a'.code + (cp - 0x1D4D0)
            in 0x1D4EA..0x1D503 -> 'a'.code + (cp - 0x1D4EA)
            // Bold Fraktur A-Z, a-z
            in 0x1D56C..0x1D585 -> 'a'.code + (cp - 0x1D56C)
            in 0x1D586..0x1D59F -> 'a'.code + (cp - 0x1D586)
            // Sans-Serif A-Z, a-z
            in 0x1D5A0..0x1D5B9 -> 'a'.code + (cp - 0x1D5A0)
            in 0x1D5BA..0x1D5D3 -> 'a'.code + (cp - 0x1D5BA)
            // Sans-Serif Bold A-Z, a-z
            in 0x1D5D4..0x1D5ED -> 'a'.code + (cp - 0x1D5D4)
            in 0x1D5EE..0x1D607 -> 'a'.code + (cp - 0x1D5EE)
            // Sans-Serif Italic A-Z, a-z
            in 0x1D608..0x1D621 -> 'a'.code + (cp - 0x1D608)
            in 0x1D622..0x1D63B -> 'a'.code + (cp - 0x1D622)
            // Sans-Serif Bold Italic A-Z, a-z
            in 0x1D63C..0x1D655 -> 'a'.code + (cp - 0x1D63C)
            in 0x1D656..0x1D66F -> 'a'.code + (cp - 0x1D656)
            // Monospace A-Z, a-z
            in 0x1D670..0x1D689 -> 'a'.code + (cp - 0x1D670)
            in 0x1D68A..0x1D6A3 -> 'a'.code + (cp - 0x1D68A)
            // Mathematical digits (Bold, Double-Struck, Sans-Serif, Sans-Serif Bold, Monospace)
            in 0x1D7CE..0x1D800 -> '0'.code + ((cp - 0x1D7CE) % 10)
            else -> -1
        }

    private fun composeNfc(scalars: List<Int>): IntArray {
        if (scalars.size <= 1) return scalars.toIntArray()
        val out = ArrayList<Int>(scalars.size)
        for (cp in scalars) {
            if (out.isNotEmpty()) {
                val last = out[out.size - 1]
                val composed = composePair(last, cp)
                if (composed != -1) {
                    out[out.size - 1] = composed
                    continue
                }
            }
            out.add(cp)
        }
        return out.toIntArray()
    }

    private fun composePair(base: Int, mark: Int): Int {
        // Hangul L + V -> LV and LV + T -> LVT
        if (base in 0x1100..0x1112 && mark in 0x1161..0x1175) {
            val lIndex = base - 0x1100
            val vIndex = mark - 0x1161
            return 0xAC00 + (lIndex * 21 + vIndex) * 28
        }
        if (base in 0xAC00..0xD7A3 && (base - 0xAC00) % 28 == 0 && mark in 0x11A8..0x11C2) {
            return base + (mark - 0x11A7)
        }
        return when (mark) {
            0x0300 ->
                when (base) {
                    'a'.code -> 0x00E0
                    'e'.code -> 0x00E8
                    'i'.code -> 0x00EC
                    'o'.code -> 0x00F2
                    'u'.code -> 0x00F9
                    else -> -1
                }
            0x0301 ->
                when (base) {
                    'a'.code -> 0x00E1
                    'c'.code -> 0x0107
                    'e'.code -> 0x00E9
                    'i'.code -> 0x00ED
                    'n'.code -> 0x0144
                    'o'.code -> 0x00F3
                    's'.code -> 0x015B
                    'u'.code -> 0x00FA
                    'y'.code -> 0x00FD
                    'z'.code -> 0x017A
                    else -> -1
                }
            0x0302 ->
                when (base) {
                    'a'.code -> 0x00E2
                    'e'.code -> 0x00EA
                    'i'.code -> 0x00EE
                    'o'.code -> 0x00F4
                    'u'.code -> 0x00FB
                    else -> -1
                }
            0x0303 ->
                when (base) {
                    'a'.code -> 0x00E3
                    'n'.code -> 0x00F1
                    'o'.code -> 0x00F5
                    else -> -1
                }
            0x0306 ->
                when (base) {
                    'a'.code -> 0x0103
                    'g'.code -> 0x011F
                    0x0438 -> 0x0439
                    else -> -1
                }
            0x0308 ->
                when (base) {
                    'a'.code -> 0x00E4
                    'e'.code -> 0x00EB
                    'i'.code -> 0x00EF
                    'o'.code -> 0x00F6
                    'u'.code -> 0x00FC
                    'y'.code -> 0x00FF
                    0x0435 -> 0x0451
                    else -> -1
                }
            0x030A ->
                when (base) {
                    'a'.code -> 0x00E5
                    'u'.code -> 0x016F
                    else -> -1
                }
            0x030C ->
                when (base) {
                    'c'.code -> 0x010D
                    'e'.code -> 0x011B
                    'r'.code -> 0x0159
                    's'.code -> 0x0161
                    'z'.code -> 0x017E
                    else -> -1
                }
            0x0326 ->
                when (base) {
                    's'.code -> 0x0219
                    't'.code -> 0x021B
                    else -> -1
                }
            0x0327 ->
                when (base) {
                    'c'.code -> 0x00E7
                    's'.code -> 0x015F
                    't'.code -> 0x0163
                    else -> -1
                }
            else -> -1
        }
    }

    internal fun punycodeEncode(input: IntArray): String? {
        var n = INITIAL_N
        var delta = 0L
        var bias = INITIAL_BIAS
        val out = StringBuilder()

        var b = 0
        for (cp in input) {
            if (cp < 0x80) {
                out.append(cp.toChar())
                b++
            }
        }
        var h = b
        if (b > 0) {
            out.append('-')
        }

        while (h < input.size) {
            var m = Int.MAX_VALUE
            for (cp in input) {
                if (cp >= n && cp < m) {
                    m = cp
                }
            }
            val step = (m - n).toLong() * (h + 1).toLong()
            delta += step
            if (delta > Int.MAX_VALUE.toLong()) return null
            n = m

            for (cp in input) {
                if (cp < n) {
                    delta++
                    if (delta > Int.MAX_VALUE.toLong()) return null
                } else if (cp == n) {
                    var q = delta.toInt()
                    var k = BASE
                    while (true) {
                        val t =
                            when {
                                k <= bias -> TMIN
                                k >= bias + TMAX -> TMAX
                                else -> k - bias
                            }
                        if (q < t) break
                        val digit = t + (q - t) % (BASE - t)
                        out.append(encodeDigit(digit))
                        q = (q - t) / (BASE - t)
                        k += BASE
                    }
                    out.append(encodeDigit(q))
                    bias = adapt(delta.toInt(), h + 1, h == b)
                    delta = 0L
                    h++
                }
            }
            delta++
            n++
        }
        return out.toString()
    }

    internal fun punycodeDecode(input: String): IntArray? {
        var n = INITIAL_N
        var i = 0
        var bias = INITIAL_BIAS
        val output = ArrayList<Int>()

        val delim = input.lastIndexOf('-')
        if (delim >= 0) {
            for (j in 0 until delim) {
                val c = input[j]
                if (c.code >= 0x80) return null
                output.add(c.code)
            }
        }

        var idx = if (delim >= 0) delim + 1 else 0
        while (idx < input.length) {
            val oldi = i
            var w = 1L
            var k = BASE
            while (true) {
                if (idx >= input.length) return null
                val digit = decodeDigit(input[idx++])
                if (digit < 0) return null
                val add = digit.toLong() * w
                if (i.toLong() + add > Int.MAX_VALUE.toLong()) return null
                i += add.toInt()
                val t =
                    when {
                        k <= bias -> TMIN
                        k >= bias + TMAX -> TMAX
                        else -> k - bias
                    }
                if (digit < t) break
                val nextW = w * (BASE - t).toLong()
                if (nextW > Int.MAX_VALUE.toLong()) return null
                w = nextW
                k += BASE
            }
            val outSizePlusOne = output.size + 1
            bias = adapt(i - oldi, outSizePlusOne, oldi == 0)
            val nAdd = i / outSizePlusOne
            if (n.toLong() + nAdd.toLong() > 0x10FFFFL) return null
            n += nAdd
            if (n in 0xD800..0xDFFF) return null
            i %= outSizePlusOne
            output.add(i, n)
            i++
        }
        return output.toIntArray()
    }

    private fun adapt(deltaInit: Int, numPoints: Int, firstTime: Boolean): Int {
        var delta = if (firstTime) deltaInit / DAMP else deltaInit ushr 1
        delta += delta / numPoints
        var k = 0
        while (delta > ((BASE - TMIN) * TMAX) / 2) {
            delta /= (BASE - TMIN)
            k += BASE
        }
        return k + (((BASE - TMIN + 1) * delta) / (delta + SKEW))
    }

    private fun encodeDigit(d: Int): Char =
        if (d < 26) ('a'.code + d).toChar() else ('0'.code + (d - 26)).toChar()

    private fun decodeDigit(c: Char): Int =
        when (c) {
            in 'a'..'z' -> c.code - 'a'.code
            in 'A'..'Z' -> c.code - 'A'.code
            in '0'..'9' -> c.code - '0'.code + 26
            else -> -1
        }
}

internal fun stringToCodePoints(s: String): IntArray? {
    val list = ArrayList<Int>(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return null
            val low = s[i + 1]
            val cp = ((c.code - 0xD800) shl 10) + (low.code - 0xDC00) + 0x10000
            list.add(cp)
            i += 2
        } else if (c.isLowSurrogate()) {
            return null
        } else {
            list.add(c.code)
            i++
        }
    }
    return list.toIntArray()
}

internal fun codePointsToString(codePoints: IntArray): String {
    val sb = StringBuilder(codePoints.size)
    for (cp in codePoints) {
        if (cp < 0x10000) {
            sb.append(cp.toChar())
        } else {
            val offset = cp - 0x10000
            sb.append((0xD800 + (offset ushr 10)).toChar())
            sb.append((0xDC00 + (offset and 0x3FF)).toChar())
        }
    }
    return sb.toString()
}

internal fun decodeUtf8Strict(bytes: ByteArray): String? {
    val sb = StringBuilder(bytes.size)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i].toInt() and 0xFF
        when {
            b0 < 0x80 -> {
                sb.append(b0.toChar())
                i += 1
            }
            b0 in 0xC2..0xDF -> {
                if (i + 1 >= bytes.size) return null
                val b1 = bytes[i + 1].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return null
                val cp = ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
                sb.append(cp.toChar())
                i += 2
            }
            b0 in 0xE0..0xEF -> {
                if (i + 2 >= bytes.size) return null
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return null
                if (b0 == 0xE0 && b1 < 0xA0) return null
                if (b0 == 0xED && b1 >= 0xA0) return null
                val cp = ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                sb.append(cp.toChar())
                i += 3
            }
            b0 in 0xF0..0xF4 -> {
                if (i + 3 >= bytes.size) return null
                val b1 = bytes[i + 1].toInt() and 0xFF
                val b2 = bytes[i + 2].toInt() and 0xFF
                val b3 = bytes[i + 3].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return null
                if (b0 == 0xF0 && b1 < 0x90) return null
                if (b0 == 0xF4 && b1 >= 0x90) return null
                val cp =
                    ((b0 and 0x07) shl 18) or
                        ((b1 and 0x3F) shl 12) or
                        ((b2 and 0x3F) shl 6) or
                        (b3 and 0x3F)
                val offset = cp - 0x10000
                sb.append((0xD800 + (offset ushr 10)).toChar())
                sb.append((0xDC00 + (offset and 0x3FF)).toChar())
                i += 4
            }
            else -> return null
        }
    }
    return sb.toString()
}
