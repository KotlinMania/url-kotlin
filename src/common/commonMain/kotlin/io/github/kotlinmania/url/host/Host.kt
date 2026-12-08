// port-lint: source host.rs
@file:OptIn(ExperimentalUnsignedTypes::class)

package io.github.kotlinmania.url.host

import io.github.kotlinmania.idna.AsciiDenyList
import io.github.kotlinmania.idna.domainToAsciiFromCow
import io.github.kotlinmania.percentencoding.CONTROLS
import io.github.kotlinmania.percentencoding.percentDecode
import io.github.kotlinmania.percentencoding.utf8PercentEncode
import io.github.kotlinmania.rustlang.alloc.alloc.Global
import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.alloc.vec.Vec
import io.github.kotlinmania.rustlang.alloc.vec.new
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiDigit
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiHexdigit
import io.github.kotlinmania.rustlang.core.char.methods.toDigit
import io.github.kotlinmania.rustlang.core.cmp.min
import io.github.kotlinmania.rustlang.core.fmt.Error
import io.github.kotlinmania.rustlang.core.fmt.fmt
import io.github.kotlinmania.rustlang.core.net.ipaddr.Ipv4Addr
import io.github.kotlinmania.rustlang.core.net.ipaddr.Ipv6Addr
import io.github.kotlinmania.rustlang.core.num.rustFromStrRadixUInt
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.rustlang.core.slice.len
import io.github.kotlinmania.rustlang.core.str.len
import io.github.kotlinmania.serderive.Deserialize
import io.github.kotlinmania.serderive.Serialize
import io.github.kotlinmania.url.parser.ParseError
import io.github.kotlinmania.url.parser.ParseResult

public sealed class HostInternal {
    public data object None : HostInternal()
    public data object Domain : HostInternal()
    public data class Ipv4(public var value: Ipv4Addr) : HostInternal()
    public data class Ipv6(public var value: Ipv6Addr) : HostInternal()

    public fun rustEquals(other: HostInternal): Boolean = this == other

    public companion object {
        public fun from(host: Host<String>): HostInternal =
            when {
                host is Host.Domain && host.value.isEmpty() -> HostInternal.None
                host is Host.Domain -> HostInternal.Domain
                host is Host.Ipv4 -> {
                    val (address) = host
                    HostInternal.Ipv4(address)
                }
                host is Host.Ipv6 -> {
                    val (address1) = host
                    HostInternal.Ipv6(address1)
                }
                else -> error("unreachable")
            }
    }
}

/**
 * The host name of an URL.
 */
public sealed class Host<S> {
    /**
     * A DNS domain name, as '.' dot-separated labels.
     * Non-ASCII labels are encoded in punycode per IDNA if this is the host of
     * a special URL, or percent encoded for non-special URLs. Hosts for
     * non-special URLs are also called opaque hosts.
     */
    public data class Domain<S>(public var value: S) : Host<S>()
    /**
     * An IPv4 address.
     * `Url.hostStr` returns the serialization of this address,
     * as four decimal integers separated by `.` dots.
     */
    public data class Ipv4<S>(public var value: Ipv4Addr) : Host<S>()
    /**
     * An IPv6 address.
     * `Url.hostStr` returns the serialization of that address between `[` and `]` brackets,
     * in the format per [RFC 5952 *A Recommendation
     * for IPv6 Address Text Representation*](https://tools.ietf.org/html/rfc5952):
     * lowercase hexadecimal with maximal `.` compression.
     */
    public data class Ipv6<S>(public var value: Ipv6Addr) : Host<S>()

    public companion object
}

/**
 * Return a copy of `self` that owns an allocated `String` but does not borrow an `Url`.
 */
public fun Host<String>.toOwned(): Host<RustAllocString> =
    when (this) {
        is Host.Domain -> {
            val (domain) = this
            Host.Domain(domain.toOwned())
        }
        is Host.Ipv4 -> {
            val (address) = this
            Host.Ipv4(address)
        }
        is Host.Ipv6 -> {
            val (address1) = this
            Host.Ipv6(address1)
        }
    }

/**
 * Parse a host: either an IPv6 address in [] square brackets, or a domain.
 *
 * <https://url.spec.whatwg.org/#host-parsing>
 */
public fun Host.Companion.parse(input: String): Result<Host<RustAllocString>, ParseError> = Host.parseCow(input).map({ i -> i.intoOwned() })

/**
 * <https://url.spec.whatwg.org/#concept-opaque-host-parser>
 */
public fun Host.Companion.parseOpaque(input: String): Result<Host<RustAllocString>, ParseError> = Host.parseOpaqueCow(input).map({ i -> i.intoOwned() })

public fun Host.Companion.parseCow(input: String): Result<Host<String>, ParseError> {
    if (input.startsWith('[')) {
        if (!input.endsWith(']')) {
            return Result.Err<Host<String>, ParseError>(ParseError.InvalidIpv6Address)
        }
        return parseIpv6addr(input.substring(1 until input.length - 1)).map({ Host.Ipv6(it) })
    }
    val domain: List<UByte> = percentDecode(input.encodeToByteArray().map { it.toUByte() }).into()
    val domain1: List<UByte> =
        when (domain) {
            is Cow.Owned -> {
                val (v) = domain
                v
            }
            // if borrowed then we can use the original cow
            is Cow.Borrowed -> when (input) {
                is Cow.Borrowed -> {
                    val (input1) = input
                    input1.encodeToByteArray().map { it.toUByte() }
                }
                is Cow.Owned -> {
                    val (input2) = input
                    input2.intoBytes()
                }
            }
        }
    val domain2 = when (val tryResult = domainToAsciiFromCow(domain1, AsciiDenyList.URL)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Host<String>, ParseError>(tryResult.errValue()) }
    if (domain2.isEmpty()) {
        return Result.Err<Host<String>, ParseError>(ParseError.EmptyHost)
    }
    return if (endsInANumber(domain2)) {
        val address = when (val tryResult = parseIpv4addr(domain2)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err<Host<String>, ParseError>((tryResult.errValue() as ParseError)); else -> error("Unexpected Result variant: $tryResult") }
        Result.Ok<Host<String>, ParseError>(Host.Ipv4(address))
    } else {
        Result.Ok<Host<String>, ParseError>(Host.Domain(domain2))
    }
}

public fun Host.Companion.parseOpaqueCow(input: String): Result<Host<String>, ParseError> {
    if (input.startsWith('[')) {
        if (!input.endsWith(']')) {
            return Result.Err<Host<String>, ParseError>(ParseError.InvalidIpv6Address)
        }
        return parseIpv6addr(input.substring(1 until input.length - 1)).map({ Host.Ipv6(it) })
    }
    val isInvalidHostChar =
        { c ->
            when (c) {
                '\u0000', '\t', '\n', '\r', ' ', '#', '/', ':', '<', '>', '?', '@', '[', '\\', ']', '^', '|' -> true
                else -> false
            }
        }
    if (input.indexOf(isInvalidHostChar).takeIf { it >= 0 } != null) {
        return Result.Err<Host<String>, ParseError>(ParseError.InvalidDomainCharacter)
    }
    // Call utf8PercentEncode and use the result.
    // Note: This returns Cow.Borrowed for single-item results (either from input
    // or from the static encoding table), and Cow.Owned for multi-item results.
    // We cannot distinguish between "borrowed from input" vs "borrowed from static table"
    // based on the Cow variant alone.
    return Result.Ok<Host<String>, ParseError>(Host.Domain(when (val matchVal = utf8PercentEncode(input, CONTROLS).into()) {
        is Cow.Owned -> {
            val (v) = matchVal
            v
        }
        // If we're borrowing, we need to check if it's the same as the input
        is Cow.Borrowed -> {
            val (v1) = matchVal
            if (v1 == input) {
                input
                // No encoding happened, reuse original
            } else {
                v1.toOwned()
                // Borrowed from static table, need to own it
            }
        }
    }))
}

public fun Host<String>.intoOwned(): Host<RustAllocString> =
    when (this) {
        is Host.Domain -> {
            val (s) = this
            Host.Domain(s.intoOwned())
        }
        is Host.Ipv4 -> {
            val (ip) = this
            Host.Ipv4(ip)
        }
        is Host.Ipv6 -> {
            val (ip1) = this
            Host.Ipv6(ip1)
        }
    }

public fun Host<String>.fmt(f: StringBuilder): Result<Unit, Error> {
    return when (this) {
        is Host.Domain -> {
            val (domain) = this
            domain.fmt(f)
        }
        is Host.Ipv4 -> {
            val (addr) = this
            addr.fmt(f)
        }
        is Host.Ipv6 -> {
            val (addr1) = this
            f.append("[")
            when (val tryResult = writeIpv6(addr1, f)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, Error>(tryResult.errValue()) }
            run { f.append("]"); Result.Ok<Unit, Error>(Unit) }
        }
    }
}

public fun <S, T> Host<S>.eq(other: Host<T>): Boolean =
    run {
        val matchVal = Pair(this, other)
        when {
            matchVal.first is Host.Domain && matchVal.second is Host.Domain -> {
                val matchElem0 = matchVal.first
                check(matchElem0 is Host.Domain)
                val (a) = matchElem0
                val matchElem1 = matchVal.second
                check(matchElem1 is Host.Domain)
                val (b) = matchElem1
                a == b
            }
            matchVal.first is Host.Ipv4 && matchVal.second is Host.Ipv4 -> {
                val matchElem2 = matchVal.first
                check(matchElem2 is Host.Ipv4)
                val (a1) = matchElem2
                val matchElem3 = matchVal.second
                check(matchElem3 is Host.Ipv4)
                val (b1) = matchElem3
                a1 == b1
            }
            matchVal.first is Host.Ipv6 && matchVal.second is Host.Ipv6 -> {
                val matchElem4 = matchVal.first
                check(matchElem4 is Host.Ipv6)
                val (a2) = matchElem4
                val matchElem5 = matchVal.second
                check(matchElem5 is Host.Ipv6)
                val (b2) = matchElem5
                a2 == b2
            }
            else -> false
        }
    }

internal fun writeIpv6(addr: Ipv6Addr, f: StringBuilder): Result<Unit, Error> {
    val segments = addr.segments()
    val (compressStart, compressEnd) = longestZeroSequence(segments)
    var i = 0
    while (i < 8) {
        if (i == compressStart) {
            f.append(":")
            if (i == 0) {
                f.append(":")
            }
            if (compressEnd < 8) {
                i = compressEnd
            } else {
                break
            }
        }
        f.append("${segments[i]}")
        if (i < 7) {
            f.append(":")
        }
        i += 1
    }
    return Result.Ok<Unit, Error>(Unit)
}

// https://url.spec.whatwg.org/#concept-ipv6-serializer step 2 and 3
internal fun longestZeroSequence(pieces: UShortArray): Pair<Int, Int> {
    var longest = -1
    var longestLength = -1
    var start = -1
    for (i in 0 until 8) {
        if (pieces[i] == 0u.toUShort()) {
            if (start < 0) {
                start = i
            }
        } else {
            if (start >= 0) {
                val length = i - start
                if (length > longestLength) {
                    longest = start
                    longestLength = length
                }
            }
            start = -1
        }
    }
    if (start >= 0) {
        val length1 = 8 - start
        if (length1 > longestLength) {
            longest = start
            longestLength = length1
        }
    }
    // https://url.spec.whatwg.org/#concept-ipv6-serializer
    // step 3: ignore lone zeroes
    return if (longestLength < 2) {
        Pair(-1, -2)
    } else {
        Pair(longest, longest + longestLength)
    }
}

/**
 * <https://url.spec.whatwg.org/#ends-in-a-number-checker>
 */
internal fun endsInANumber(input: String): Boolean {
    val parts = input.rsplit('.')
    val last = parts.next()!!
    val last2 =
        if (last.isEmpty()) {
            when (val matchVal = parts.next()) {
                null -> {
                    return false
                }
                else -> {
                    val last1 = matchVal
                    last1
                }
            }
        } else {
            last
        }
    if (!last2.isEmpty() && last2.encodeToByteArray().map { it.toUByte() }.all({ c -> c.isAsciiDigit() })) {
        return true
    }
    return parseIpv4number(last2).isOk()
}

/**
 * <https://url.spec.whatwg.org/#ipv4-number-parser>
 * Ok(None) means the input is a valid number, but it overflows a `UInt`.
 */
internal fun parseIpv4number(input: String): Result<UInt?, Unit> {
    var input1 = input
    if (input1.isEmpty()) {
        return Result.Err<UInt?, Unit>(Unit)
    }
    var r = 10
    if (input1.startsWith("0x") || input1.startsWith("0X")) {
        input1 = input1.substring(2)
        r = 16
    } else if (input1.length >= 2 && input1.startsWith('0')) {
        input1 = input1.substring(1)
        r = 8
    }
    if (input1.isEmpty()) {
        return Result.Ok<UInt?, Unit>(0)
    }
    val validNumber =
        when (r) {
            8 -> input1.encodeToByteArray().map { it.toUByte() }.all({ c -> (48u.toUByte()..55u.toUByte()).contains(c) })
            10 -> input1.encodeToByteArray().map { it.toUByte() }.all({ c -> c.isAsciiDigit() })
            16 -> input1.encodeToByteArray().map { it.toUByte() }.all({ c -> c.isAsciiHexdigit() })
            else -> false
        }
    if (!validNumber) {
        return Result.Err<UInt?, Unit>(Unit)
    }
    return run {
        val matchVal = rustFromStrRadixUInt(input1, r.toUInt())
        when (matchVal) { is Result.Ok -> {
            val num = matchVal.okValue()
            Result.Ok<UInt?, Unit>(num)
        }; is Result.Err -> {
            Result.Ok<UInt?, Unit>(null)
        } }
    }
}

/**
 * <https://url.spec.whatwg.org/#concept-ipv4-parser>
 */
internal fun parseIpv4addr(input: String): ParseResult<Ipv4Addr> {
    val parts: Vec<String, Global> = Vec.from(input.split('.').toList())
    if (parts.last() == "") {
        parts.pop()
    }
    if (parts.len() > 4) {
        return Result.Err(ParseError.InvalidIpv4Address)
    }
    val numbers: Vec<UInt, Global> = Vec.new()
    for (part in parts) {
        run {
            val matchVal = parseIpv4number(part)
            when {
                matchVal is Result.Ok && matchVal.okValue() != null -> {
                    val okValueVal = matchVal.okValue()!!
                    val n = okValueVal
                    numbers.push(n)
                }
                matchVal is Result.Ok && matchVal.okValue() == null -> { return Result.Err(ParseError.InvalidIpv4Address) }
                // u32 overflow
                matchVal is Result.Err -> { return Result.Err(ParseError.InvalidIpv4Address) }
                else -> error("unreachable")
            }
        }
    }
    var ipv4 = (numbers.pop() ?: error("a non-empty list of numbers"))
    // Equivalent to: ipv4 >= 256 ** (4 − numbers.len())
    if (ipv4 > UInt.MAX_VALUE shr (8u * numbers.len().toUInt()).toInt()) {
        return Result.Err(ParseError.InvalidIpv4Address)
    }
    if (numbers.any({ x -> x > 255u })) {
        return Result.Err(ParseError.InvalidIpv4Address)
    }
    for ((counter, n1) in numbers.mapIndexed { index, item -> Pair(index, item) }) {
        ipv4 += n1 shl (8u * (3u - counter.toUInt())).toInt()
    }
    return Result.Ok(Ipv4Addr.from(ipv4))
}

/**
 * <https://url.spec.whatwg.org/#concept-ipv6-parser>
 */
internal fun parseIpv6addr(input: String): ParseResult<Ipv6Addr> {
    val input1 = input.encodeToByteArray().map { it.toUByte() }
    val len = input1.size
    var isIpV4 = false
    val pieces = mutableListOf(0, 0, 0, 0, 0, 0, 0, 0)
    var piecePointer = 0
    var compressPointer: HostInternal? = null
    var i = 0
    if (len < 2) {
        return Result.Err(ParseError.InvalidIpv6Address)
    }
    if (input1[0] == 58u.toUByte()) {
        if (input1[1] != 58u.toUByte()) {
            return Result.Err(ParseError.InvalidIpv6Address)
        }
        i = 2
        piecePointer = 1
        compressPointer = 1
    }
    while (i < len) {
        if (piecePointer == 8) {
            return Result.Err(ParseError.InvalidIpv6Address)
        }
        if (input1[i] == 58u.toUByte()) {
            if (compressPointer != null) {
                return Result.Err(ParseError.InvalidIpv6Address)
            }
            i += 1
            piecePointer += 1
            compressPointer = piecePointer
            continue
        }
        val start = i
        val end = min(len, start + 4)
        var value = 0u.toUShort()
        while (i < end) {
            when (val matchVal = (input1[i].toInt().toChar()).toDigit(16u)) {
                null -> { break }
                else -> {
                    val digit = matchVal
                    value = (value * 0x10u.toUShort() + digit.toUShort()).toUShort()
                    i += 1
                }
            }
        }
        if (i < len) {
            when (input1[i]) {
                46u.toUByte() -> {
                    if (i == start) {
                        return Result.Err(ParseError.InvalidIpv6Address)
                    }
                    i = start
                    if (piecePointer > 6) {
                        return Result.Err(ParseError.InvalidIpv6Address)
                    }
                    isIpV4 = true
                }
                58u.toUByte() -> {
                    i += 1
                    if (i == len) {
                        return Result.Err(ParseError.InvalidIpv6Address)
                    }
                }
                else -> { return Result.Err(ParseError.InvalidIpv6Address) }
            }
        }
        if (isIpV4) {
            break
        }
        pieces[piecePointer] = value
        piecePointer += 1
    }
    if (isIpV4) {
        if (piecePointer > 6) {
            return Result.Err(ParseError.InvalidIpv6Address)
        }
        var numbersSeen = 0
        while (i < len) {
            if (numbersSeen > 0) {
                if (numbersSeen < 4 && (i < len && input1[i] == 46u.toUByte())) {
                    i += 1
                } else {
                    return Result.Err(ParseError.InvalidIpv6Address)
                }
            }
            var ipv4Piece: HostInternal? = null
            while (i < len) {
                val digit1 =
                    when (val matchVal1 = input1[i]) {
                        in 48u.toUByte()..57u.toUByte() -> {
                            val c = matchVal1
                            (c - 48u.toUByte()).toUByte()
                        }
                        else -> { break }
                    }
                when (ipv4Piece) {
                    null -> ipv4Piece = digit1.toUShort()
                    0 -> { return Result.Err(ParseError.InvalidIpv6Address) }
                    // No leading zero
                    else -> {
                        var v = ipv4Piece
                        v = v * 10u.toUShort() + digit1.toUShort()
                        if (v > 255) {
                            return Result.Err(ParseError.InvalidIpv6Address)
                        }
                    }
                }
                i += 1
            }
            pieces[piecePointer] = if (ipv4Piece != null) {
                val v1 = ipv4Piece
                pieces[piecePointer] * 0x100 + v1
            } else {
                return Result.Err(ParseError.InvalidIpv6Address)
            }
            numbersSeen += 1
            if (numbersSeen == 2 || numbersSeen == 4) {
                piecePointer += 1
            }
        }
        if (numbersSeen != 4) {
            return Result.Err(ParseError.InvalidIpv6Address)
        }
    }
    if (i < len) {
        return Result.Err(ParseError.InvalidIpv6Address)
    }
    when {
        compressPointer != null -> {
            val compressPointer1 = compressPointer
            var swaps = piecePointer - compressPointer1
            piecePointer = 7
            while (swaps > 0) {
                pieces.swap(piecePointer, compressPointer1 + swaps - 1)
                swaps -= 1
                piecePointer -= 1
            }
        }
        else -> {
            if (piecePointer != 8) {
                return Result.Err(ParseError.InvalidIpv6Address)
            }
        }
    }
    return Result.Ok(Ipv6Addr.new(pieces[0], pieces[1], pieces[2], pieces[3], pieces[4], pieces[5], pieces[6], pieces[7]))
}
