// port-lint: source host.rs
package io.github.kotlinmania.url

/**
 * The host name of an URL.
 */
public sealed class Host<out T> {
    /**
     * A DNS domain name, as '.' dot-separated labels.
     * Non-ASCII labels are encoded in punycode per IDNA if this is the host of
     * a special URL, or percent encoded for non-special URLs.
     */
    public data class Domain<T>(
        val domain: T,
    ) : Host<T>() {
        override fun toString(): String = domain.toString()
    }

    /**
     * An IPv4 address.
     */
    public data class Ipv4(
        val address: String,
    ) : Host<Nothing>() {
        override fun toString(): String = address
    }

    /**
     * An IPv6 address.
     */
    public data class Ipv6(
        val address: String,
    ) : Host<Nothing>() {
        override fun toString(): String = "[${formatIpv6(address)}]"
    }

    /**
     * Return a copy of self that owns a String.
     */
    public fun toOwned(): Host<String> =
        when (this) {
            is Domain -> Domain(domain.toString())
            is Ipv4 -> Ipv4(address)
            is Ipv6 -> Ipv6(address)
        }

    public fun intoOwned(): Host<String> = toOwned()

    internal fun toInternal(): HostInternal =
        when (this) {
            is Domain<*> -> if (domain.toString().isEmpty()) HostInternal.None else HostInternal.Domain
            is Ipv4 -> HostInternal.Ipv4(address)
            is Ipv6 -> HostInternal.Ipv6(address)
        }

    public fun eq(other: Host<*>): Boolean = this == other

    public fun fmt(): String = toString()

    override fun toString(): String =
        when (this) {
            is Domain<*> -> domain.toString()
            is Ipv4 -> address
            is Ipv6 -> "[${formatIpv6(address)}]"
        }

    override fun equals(other: Any?): Boolean =
        when {
            other !is Host<*> -> false
            this is Domain<*> && other is Domain<*> -> domain == other.domain
            this is Ipv4 && other is Ipv4 -> address == other.address
            this is Ipv6 && other is Ipv6 -> address == other.address
            else -> false
        }

    override fun hashCode(): Int =
        when (this) {
            is Domain<*> -> domain.hashCode()
            is Ipv4 -> address.hashCode()
            is Ipv6 -> address.hashCode()
        }

    public companion object {
        /**
         * Parse a host: either an IPv6 address in [] square brackets, or a domain.
         */
        public fun parse(host: String): ParseResult<Host<String>> {
            if (host.isEmpty()) return ParseResult.success(Domain(""))
            if (host.startsWith("[")) {
                if (!host.endsWith("]")) {
                    return ParseResult.failure(ParseError.InvalidIpv6Address)
                }
                val inner = host.substring(1, host.length - 1)
                val parsed = parseIpv6Addr(inner)
                if (parsed.isSuccess) return ParseResult.success(Ipv6(parsed.getOrThrow()))
                return ParseResult.failure(ParseError.InvalidIpv6Address)
            }
            val ascii =
                Idna.domainToAscii(host)
                    ?: return ParseResult.failure(
                        if (host.any { it.code >= 0x80 }) {
                            ParseError.IdnaError
                        } else {
                            ParseError.InvalidDomainCharacter
                        },
                    )
            if (ascii.isEmpty()) return ParseResult.failure(ParseError.EmptyHost)
            if (endsInANumber(ascii)) {
                val parsedV4 = parseIpv4Addr(ascii) ?: return ParseResult.failure(ParseError.InvalidIpv4Address)
                return ParseResult.success(Ipv4(parsedV4))
            }
            if (isValidDomain(ascii)) return ParseResult.success(Domain(ascii))
            return ParseResult.failure(ParseError.InvalidDomainCharacter)
        }

        public fun parseCow(input: String): ParseResult<Host<String>> = parse(input)

        /**
         * Parse an opaque host.
         */
        public fun parseOpaque(input: String): ParseResult<Host<String>> {
            if (input.startsWith("[")) {
                if (!input.endsWith("]")) {
                    return ParseResult.failure(ParseError.InvalidIpv6Address)
                }
                val inner = input.substring(1, input.length - 1)
                val parsed = parseIpv6Addr(inner)
                if (parsed.isSuccess) return ParseResult.success(Ipv6(parsed.getOrThrow()))
                return ParseResult.failure(ParseError.InvalidIpv6Address)
            }

            fun isInvalidHostChar(c: Char): Boolean =
                c in "\u0000\t\n\r #/:<>?@[\\]^|"

            for (c in input) {
                if (isInvalidHostChar(c)) {
                    return ParseResult.failure(ParseError.InvalidDomainCharacter)
                }
            }

            val encoded = PercentEncoding.utf8PercentEncode(input, PercentEncoding::shouldEncodeControls)
            return ParseResult.success(Domain(encoded))
        }

        public fun parseOpaqueCow(input: String): ParseResult<Host<String>> = parseOpaque(input)

        public fun from(host: Host<String>): Host<String> = host
    }
}

internal sealed class HostInternal {
    data object None : HostInternal()

    data object Domain : HostInternal()

    data class Ipv4(
        val address: String,
    ) : HostInternal()

    data class Ipv6(
        val address: String,
    ) : HostInternal()

    companion object {
        fun from(host: Host<*>): HostInternal = host.toInternal()
    }

    override fun equals(other: Any?): Boolean =
        when {
            other !is HostInternal -> false
            this is None && other is None -> true
            this is Domain && other is Domain -> true
            this is Ipv4 && other is Ipv4 -> address == other.address
            this is Ipv6 && other is Ipv6 -> address == other.address
            else -> false
        }

    override fun hashCode(): Int =
        when (this) {
            is None -> 0
            is Domain -> 1
            is Ipv4 -> address.hashCode()
            is Ipv6 -> address.hashCode()
        }
}

internal fun parseIpv4Number(s: String): ULong? {
    if (s.isEmpty()) return null
    return when {
        s.startsWith("0x") || s.startsWith("0X") -> {
            val hex = s.substring(2)
            if (hex.isEmpty()) {
                0uL
            } else if (hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) {
                null
            } else {
                hex.toULongOrNull(16)
            }
        }

        s.startsWith("0") && s.length > 1 -> {
            if (s.any { it !in '0'..'7' }) null else s.substring(1).toULongOrNull(8)
        }

        else -> {
            if (s.any { it !in '0'..'9' }) null else s.toULongOrNull(10)
        }
    }
}

internal fun parseIpv4Addr(s: String): String? {
    if (s.isEmpty()) return null
    val rawParts = s.split('.')
    val parts =
        if (rawParts.last().isEmpty()) {
            if (rawParts.size > 1) rawParts.dropLast(1) else return null
        } else {
            rawParts
        }
    if (parts.isEmpty() || parts.size > 4 || parts.any { it.isEmpty() }) return null
    val nums = parts.map { parseIpv4Number(it) ?: return null }
    val addr: ULong =
        when (parts.size) {
            1 -> {
                if (nums[0] > 0xFFFFFFFFuL) return null else nums[0]
            }

            2 -> {
                if (nums[0] > 0xFFuL || nums[1] > 0xFFFFFFuL) {
                    return null
                } else {
                    (nums[0] shl 24) or nums[1]
                }
            }

            3 -> {
                if (nums[0] > 0xFFuL || nums[1] > 0xFFuL || nums[2] > 0xFFFFuL) {
                    return null
                } else {
                    (nums[0] shl 24) or (nums[1] shl 16) or nums[2]
                }
            }

            4 -> {
                if (nums.any { it > 0xFFuL }) {
                    return null
                } else {
                    (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or nums[3]
                }
            }

            else -> {
                return null
            }
        }
    return "${(addr shr 24) and 0xFFuL}.${(addr shr 16) and 0xFFuL}.${(addr shr 8) and 0xFFuL}.${addr and 0xFFuL}"
}

internal fun isValidIpv4(s: String): Boolean = parseIpv4Addr(s) != null

internal fun isValidIpv6(s: String): Boolean = parseIpv6Addr(s).isSuccess

internal fun isValidDomain(s: String): Boolean {
    if (s.isEmpty()) return true
    if (s.contains("..")) return false
    val labels = s.split('.')
    for (idx in labels.indices) {
        val label = labels[idx]
        if (label.isEmpty()) {
            if (idx != 0 && idx != labels.lastIndex) return false
            continue
        }
        if (label.startsWith('-') || label.endsWith('-')) return false
        for (c in label) {
            val isAsciiValid =
                c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_'
            if (!isAsciiValid) return false
        }
    }
    return true
}

internal fun expandIpv6(short: String): String {
    val parts = short.split("::", limit = 2)
    val left = if (parts[0].isEmpty()) emptyList() else parts[0].split(':').filter { it.isNotEmpty() }
    val right = if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].split(':').filter { it.isNotEmpty() } else emptyList()
    val groups = mutableListOf<String>()
    for (g in left) groups.add(g.padStart(4, '0').lowercase())
    val fillCount = 8 - left.size - right.size
    repeat(fillCount) { groups.add("0000") }
    for (g in right) groups.add(g.padStart(4, '0').lowercase())
    return groups.joinToString(":")
}

internal fun longestZeroSequence(pieces: List<Int>): Pair<Int, Int> {
    var longest = -1
    var longestLength = -1
    var start = -1
    for (i in 0 until 8) {
        if (pieces[i] == 0) {
            if (start < 0) start = i
        } else {
            if (start >= 0) {
                val len = i - start
                if (len > longestLength) {
                    longest = start
                    longestLength = len
                }
                start = -1
            }
        }
    }
    if (start >= 0) {
        val len = 8 - start
        if (len > longestLength) {
            longest = start
            longestLength = len
        }
    }

    return if (longestLength < 2) {
        Pair(-1, -2)
    } else {
        Pair(longest, longest + longestLength)
    }
}

internal fun writeIpv6(pieces: List<Int>, sb: StringBuilder) {
    val (compressStart, compressEnd) = longestZeroSequence(pieces)
    var i = 0
    while (i < 8) {
        if (i == compressStart) {
            sb.append(':')
            if (i == 0) sb.append(':')
            if (compressEnd < 8) {
                i = compressEnd
            } else {
                break
            }
        }
        sb.append(pieces[i].toString(16))
        if (i < 7) {
            sb.append(':')
        }
        i++
    }
}

internal fun formatIpv6(expandedAddress: String): String {
    val pieces = expandedAddress.split(':').map { it.toInt(16) }
    if (pieces.size != 8) return expandedAddress
    val sb = StringBuilder()
    writeIpv6(pieces, sb)
    return sb.toString()
}

internal fun shortenIpv6(expanded: String): String = formatIpv6(expanded)

internal fun endsInANumber(s: String): Boolean {
    val parts = s.split('.')
    if (parts.isEmpty()) return false
    val last =
        if (parts.last().isEmpty()) {
            if (parts.size >= 2) parts[parts.size - 2] else return false
        } else {
            parts.last()
        }
    if (last.isNotEmpty() && last.all { it in '0'..'9' }) return true
    return parseIpv4Number(last) != null
}

internal fun parseIpv6Addr(input: String): ParseResult<String> {
    if (input.isEmpty()) return ParseResult.failure(ParseError.InvalidIpv6Address)
    if (input.count { it == ':' } > 7) return ParseResult.failure(ParseError.InvalidIpv6Address)
    val hasDoubleColon = "::" in input
    if (hasDoubleColon && input.split("::").size > 2) return ParseResult.failure(ParseError.InvalidIpv6Address)

    fun parseHexPiece(s: String): String? {
        if (s.isEmpty() || s.length > 4) return null
        if (s.any { c -> c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F' }) return null
        return s.padStart(4, '0').lowercase()
    }

    val parts = input.split("::", limit = 2)
    val leftPieces = if (parts[0].isNotEmpty()) parts[0].split(':') else emptyList()
    val rightPieces = if (parts.size > 1 && parts[1].isNotEmpty()) parts[1].split(':') else emptyList()

    val leftGroups = mutableListOf<String>()
    for (piece in leftPieces) {
        leftGroups.add(parseHexPiece(piece) ?: return ParseResult.failure(ParseError.InvalidIpv6Address))
    }

    val rightHexGroups = mutableListOf<String>()
    val ipv4Groups = mutableListOf<String>()

    if (rightPieces.isNotEmpty()) {
        val last = rightPieces.last()
        if (last.contains('.')) {
            val ipv4Addr = parseIpv4Addr(last) ?: return ParseResult.failure(ParseError.InvalidIpv6Address)
            val nums = ipv4Addr.split('.').map { it.toInt() }
            ipv4Groups.add((nums[0] * 256 + nums[1]).toString(16).padStart(4, '0').lowercase())
            ipv4Groups.add((nums[2] * 256L + nums[3]).toString(16).padStart(4, '0').lowercase())
            for (piece in rightPieces.dropLast(1)) {
                rightHexGroups.add(parseHexPiece(piece) ?: return ParseResult.failure(ParseError.InvalidIpv6Address))
            }
        } else {
            for (piece in rightPieces) {
                rightHexGroups.add(parseHexPiece(piece) ?: return ParseResult.failure(ParseError.InvalidIpv6Address))
            }
        }
    }

    val totalGroups = leftGroups.size + rightHexGroups.size + ipv4Groups.size
    val fillCount = 8 - totalGroups

    if (fillCount < 0) return ParseResult.failure(ParseError.InvalidIpv6Address)
    if (fillCount > 0 && !hasDoubleColon) return ParseResult.failure(ParseError.InvalidIpv6Address)

    val allGroups = mutableListOf<String>()
    allGroups.addAll(leftGroups)
    repeat(fillCount) { allGroups.add("0000") }
    allGroups.addAll(rightHexGroups)
    allGroups.addAll(ipv4Groups)

    if (allGroups.size != 8) return ParseResult.failure(ParseError.InvalidIpv6Address)

    return ParseResult.success(allGroups.joinToString(":"))
}
