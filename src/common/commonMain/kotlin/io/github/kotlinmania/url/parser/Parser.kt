// port-lint: source parser.rs
@file:OptIn(ExperimentalUnsignedTypes::class)

package io.github.kotlinmania.url.parser

import io.github.kotlinmania.formurlencoded.EncodingOverride
import io.github.kotlinmania.idna.Errors
import io.github.kotlinmania.percentencoding.AsciiSet
import io.github.kotlinmania.percentencoding.CONTROLS
import io.github.kotlinmania.percentencoding.percentEncode
import io.github.kotlinmania.percentencoding.utf8PercentEncode
import io.github.kotlinmania.rustlang.alloc.str.Chars
import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiAlphabetic
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiHexdigit
import io.github.kotlinmania.rustlang.core.char.methods.toAsciiLowercase
import io.github.kotlinmania.rustlang.core.char.methods.toDigit
import io.github.kotlinmania.rustlang.core.clone.clone
import io.github.kotlinmania.rustlang.core.error.Error
import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
import io.github.kotlinmania.rustlang.core.mem.RustMutableReference
import io.github.kotlinmania.rustlang.core.mem.allocateNativeCell
import io.github.kotlinmania.rustlang.core.mem.get
import io.github.kotlinmania.rustlang.core.ops.range.Bound
import io.github.kotlinmania.rustlang.core.ops.range.RangeBounds
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.rustlang.core.slice.len
import io.github.kotlinmania.rustlang.core.slice.splitFirst
import io.github.kotlinmania.rustlang.core.str.fromUtf8Unchecked
import io.github.kotlinmania.rustlang.core.str.len
import io.github.kotlinmania.rustlang.core.str.rustChars
import io.github.kotlinmania.url.Url
import io.github.kotlinmania.url.host.Host
import io.github.kotlinmania.url.host.HostInternal
import io.github.kotlinmania.url.host.parse
import io.github.kotlinmania.url.host.parseCow
import io.github.kotlinmania.url.host.parseOpaqueCow
import io.github.kotlinmania.url.parser.SyntaxViolation.Backslash
import io.github.kotlinmania.url.parser.SyntaxViolation.ExpectedDoubleSlash
import io.github.kotlinmania.url.parser.SyntaxViolation.ExpectedFileDoubleSlash

public fun interface FnCallback {
    public operator fun invoke(arg0: Char): Boolean
}

/**
 * https://url.spec.whatwg.org/#fragment-percent-encode-set
 */
public val FRAGMENT: AsciiSet = CONTROLS.add(32u.toUByte()).add(34u.toUByte()).add(60u.toUByte()).add(62u.toUByte()).add(96u.toUByte())

/**
 * https://url.spec.whatwg.org/#path-percent-encode-set
 */
public val PATH: AsciiSet = FRAGMENT.add(35u.toUByte()).add(63u.toUByte()).add(123u.toUByte()).add(125u.toUByte())

/**
 * https://url.spec.whatwg.org/#userinfo-percent-encode-set
 */
public val USERINFO: AsciiSet = PATH.add(47u.toUByte()).add(58u.toUByte()).add(59u.toUByte()).add(61u.toUByte()).add(64u.toUByte()).add(91u.toUByte()).add(92u.toUByte()).add(93u.toUByte()).add(94u.toUByte()).add(124u.toUByte())

public val PATH_SEGMENT: AsciiSet = PATH.add(47u.toUByte()).add(37u.toUByte())

// The backslash (\) character is treated as a path separator in special URLs
// so it needs to be additionally escaped in that case.
public val SPECIAL_PATH_SEGMENT: AsciiSet = PATH_SEGMENT.add(92u.toUByte())

// https://url.spec.whatwg.org/#query-state
public val QUERY: AsciiSet = CONTROLS.add(32u.toUByte()).add(34u.toUByte()).add(35u.toUByte()).add(60u.toUByte()).add(62u.toUByte())

public val SPECIAL_QUERY: AsciiSet = QUERY.add(39u.toUByte())

public typealias ParseResult<T> = Result<T, ParseError>

/**
 * Errors that can occur during parsing.
 *
 * This may be extended in the future so exhaustive matching is
 * forbidden.
 */
public sealed class ParseError : Error {
    public data object EmptyHost : ParseError()
    public data object IdnaError : ParseError()
    public data object InvalidPort : ParseError()
    public data object InvalidIpv4Address : ParseError()
    public data object InvalidIpv6Address : ParseError()
    public data object InvalidDomainCharacter : ParseError()
    public data object RelativeUrlWithoutBase : ParseError()
    public data object RelativeUrlWithCannotBeABaseBase : ParseError()
    public data object SetHostOnCannotBeABaseUrl : ParseError()
    public data object Overflow : ParseError()

    public fun rustEquals(other: ParseError): Boolean = this == other

    private fun kmDiscriminant(): Int =
        when (this) {
        EmptyHost -> 0
        IdnaError -> 1
        InvalidPort -> 2
        InvalidIpv4Address -> 3
        InvalidIpv6Address -> 4
        InvalidDomainCharacter -> 5
        RelativeUrlWithoutBase -> 6
        RelativeUrlWithCannotBeABaseBase -> 7
        SetHostOnCannotBeABaseUrl -> 8
        Overflow -> 9
        }

    public fun toByte(): Byte = kmDiscriminant().toByte()

    public fun toUByte(): UByte = kmDiscriminant().toUByte()

    public fun toShort(): Short = kmDiscriminant().toShort()

    public fun toUShort(): UShort = kmDiscriminant().toUShort()

    public fun toInt(): Int = kmDiscriminant()

    public fun toUInt(): UInt = kmDiscriminant().toUInt()

    public fun toLong(): Long = kmDiscriminant().toLong()

    public fun toULong(): ULong = kmDiscriminant().toULong()

    public open fun fmt(fmt: StringBuilder): Result<Unit, io.github.kotlinmania.rustlang.core.fmt.Error> =
        when (this) {
            ParseError.EmptyHost -> run { fmt.append("empty host"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.IdnaError -> run { fmt.append("invalid international domain name"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.InvalidPort -> run { fmt.append("invalid port number"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.InvalidIpv4Address -> run { fmt.append("invalid IPv4 address"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.InvalidIpv6Address -> run { fmt.append("invalid IPv6 address"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.InvalidDomainCharacter -> run { fmt.append("invalid domain character"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.RelativeUrlWithoutBase -> run { fmt.append("relative URL without a base"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.RelativeUrlWithCannotBeABaseBase -> run { fmt.append("relative URL with a cannot-be-a-base base"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.SetHostOnCannotBeABaseUrl -> run { fmt.append("a cannot-be-a-base URL doesn’t have a host to set"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
            ParseError.Overflow -> run { fmt.append("URLs more than 4 GB are not supported"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
        }

    public companion object {
        public fun from(arg0: Errors): ParseError = ParseError.IdnaError
    }
}

/**
 * Non-fatal syntax violations that can occur during parsing.
 *
 * This may be extended in the future so exhaustive matching is
 * forbidden.
 */
public sealed class SyntaxViolation {
    /**
     * ```text
     * backslash
     * ```
     */
    public data object Backslash : SyntaxViolation()
    /**
     * ```text
     * leading or trailing control or space character are ignored in URLs
     * ```
     */
    public data object C0SpaceIgnored : SyntaxViolation()
    /**
     * ```text
     * embedding authentication information (username or password) in an URL is not recommended
     * ```
     */
    public data object EmbeddedCredentials : SyntaxViolation()
    /**
     * ```text
     * expected //
     * ```
     */
    public data object ExpectedDoubleSlash : SyntaxViolation()
    /**
     * ```text
     * expected // after file:
     * ```
     */
    public data object ExpectedFileDoubleSlash : SyntaxViolation()
    /**
     * ```text
     * file: with host and Windows drive letter
     * ```
     */
    public data object FileWithHostAndWindowsDrive : SyntaxViolation()
    /**
     * ```text
     * non-URL code point
     * ```
     */
    public data object NonUrlCodePoint : SyntaxViolation()
    /**
     * ```text
     * NULL characters are ignored in URL fragment identifiers
     * ```
     */
    public data object NullInFragment : SyntaxViolation()
    /**
     * ```text
     * expected 2 hex digits after %
     * ```
     */
    public data object PercentDecode : SyntaxViolation()
    /**
     * ```text
     * tabs or newlines are ignored in URLs
     * ```
     */
    public data object TabOrNewlineIgnored : SyntaxViolation()
    /**
     * ```text
     * unencoded @ sign in username or password
     * ```
     */
    public data object UnencodedAtSign : SyntaxViolation()

    public fun rustEquals(other: SyntaxViolation): Boolean = this == other

    private fun kmDiscriminant(): Int =
        when (this) {
        Backslash -> 0
        C0SpaceIgnored -> 1
        EmbeddedCredentials -> 2
        ExpectedDoubleSlash -> 3
        ExpectedFileDoubleSlash -> 4
        FileWithHostAndWindowsDrive -> 5
        NonUrlCodePoint -> 6
        NullInFragment -> 7
        PercentDecode -> 8
        TabOrNewlineIgnored -> 9
        UnencodedAtSign -> 10
        }

    public fun toByte(): Byte = kmDiscriminant().toByte()

    public fun toUByte(): UByte = kmDiscriminant().toUByte()

    public fun toShort(): Short = kmDiscriminant().toShort()

    public fun toUShort(): UShort = kmDiscriminant().toUShort()

    public fun toInt(): Int = kmDiscriminant()

    public fun toUInt(): UInt = kmDiscriminant().toUInt()

    public fun toLong(): Long = kmDiscriminant().toLong()

    public fun toULong(): ULong = kmDiscriminant().toULong()

    public open fun description(): String =
        (when (this) {
            SyntaxViolation.Backslash -> "backslash"
            SyntaxViolation.C0SpaceIgnored -> "leading or trailing control or space character are ignored in URLs"
            SyntaxViolation.EmbeddedCredentials -> "embedding authentication information (username or password) in an URL is not recommended"
            SyntaxViolation.ExpectedDoubleSlash -> "expected //"
            SyntaxViolation.ExpectedFileDoubleSlash -> "expected // after file:"
            SyntaxViolation.FileWithHostAndWindowsDrive -> "file: with host and Windows drive letter"
            SyntaxViolation.NonUrlCodePoint -> "non-URL code point"
            SyntaxViolation.NullInFragment -> "NULL characters are ignored in URL fragment identifiers"
            SyntaxViolation.PercentDecode -> "expected 2 hex digits after %"
            SyntaxViolation.TabOrNewlineIgnored -> "tabs or newlines are ignored in URLs"
            SyntaxViolation.UnencodedAtSign -> "unencoded @ sign in username or password"
        }).asStr()

    public open fun fmt(f: StringBuilder): Result<Unit, io.github.kotlinmania.rustlang.core.fmt.Error> = run { f.append(this.description().asStr()); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }
}

public sealed class SchemeType {
    public data object File : SchemeType()
    public data object SpecialNotFile : SchemeType()
    public data object NotSpecial : SchemeType()

    public fun rustEquals(other: SchemeType): Boolean = this == other

    private fun kmDiscriminant(): Int =
        when (this) {
        File -> 0
        SpecialNotFile -> 1
        NotSpecial -> 2
        }

    public fun toByte(): Byte = kmDiscriminant().toByte()

    public fun toUByte(): UByte = kmDiscriminant().toUByte()

    public fun toShort(): Short = kmDiscriminant().toShort()

    public fun toUShort(): UShort = kmDiscriminant().toUShort()

    public fun toInt(): Int = kmDiscriminant()

    public fun toUInt(): UInt = kmDiscriminant().toUInt()

    public fun toLong(): Long = kmDiscriminant().toLong()

    public fun toULong(): ULong = kmDiscriminant().toULong()

    public open fun isSpecial(): Boolean =
        !when (this) {
            SchemeType.NotSpecial -> true
            else -> false
        }

    public open fun isFile(): Boolean =
        when (this) {
            SchemeType.File -> true
            else -> false
        }
}

public fun fromSchemeType(s: String): SchemeType =
    when (s) {
        "http", "https", "ws", "wss", "ftp" -> SchemeType.SpecialNotFile
        "file" -> SchemeType.File
        else -> SchemeType.NotSpecial
    }

public fun defaultPort(scheme: String): UShort? =
    when (scheme) {
        "http", "ws" -> 80u.toUShort()
        "https", "wss" -> 443u.toUShort()
        "ftp" -> 21u.toUShort()
        else -> null
    }

public open class Input(
    public var chars: Chars,
) : Iterable<Char> {
    override fun iterator(): Iterator<Char> = object : AbstractIterator<Char>() {
        override fun computeNext() {
            when (val v = this@Input.next()) {
                null -> done()
                else -> setNext(v)
            }
        }
    }

    public open fun clone(): Input = Input(chars)

    public open fun isEmpty(): Boolean = this.clone().next() == null

    public open fun <P> startsWith(p: P, splitPrefixPFn: (P, Input) -> Boolean): Boolean = splitPrefixPFn(p, this.clone())

    public open fun <P> splitPrefix(p: P, splitPrefixPFn: (P, Input) -> Boolean): Input? {
        val remaining = this.clone()
        return if (splitPrefixPFn(p, remaining)) {
            remaining
        } else {
            null
        }
    }

    public open fun splitFirst(): Pair<Char?, Input> {
        val remaining = this.clone()
        return Pair(remaining.next(), remaining)
    }

    public open fun countMatching(f: (Char) -> Boolean): Pair<UInt, Input> {
        var count = 0
        var remaining = this.clone()
        while (true) {
            val input = remaining.clone()
            if (run {
                val matchVal = input.next()
                when {
                    matchVal != null && f(matchVal) -> true
                    else -> false
                }
            }) {
                remaining = input
                count += 1
            } else {
                return Pair(count, remaining)
            }
        }
    }

    public open fun nextUtf8(): Pair<Char, String>? {
        while (true) {
            val utf8 = this.chars.asStr()
            when (val matchVal = this.chars.next()) {
                null -> { return null }
                else -> {
                    val c = matchVal
                    if (!asciiTabOrNewLine(c)) {
                        return Pair(c, utf8.substring(0 until c.lenUtf8()))
                    }
                }
            }
        }
    }

    public open fun next(): Char? = this.chars.byRef().find({ c -> !asciiTabOrNewLine(c) })

    public open fun sizeHint(): Pair<Int, Int?> = Pair(0, this.chars.asStr().length)

    public companion object {
        public fun newNoTrim(input: String): Input = Input(chars = input.rustChars())

        public fun newTrimTabAndNewlines(originalInput: String, vfn: (SyntaxViolation) -> Unit?): Input {
            val input = originalInput.trimMatches(::asciiTabOrNewLine)
            if (vfn != null) {
                val vfn1 = vfn
                if (input.length < originalInput.length) {
                    vfn1(SyntaxViolation.C0SpaceIgnored)
                }
                if (input.rustChars().any(::asciiTabOrNewLine)) {
                    vfn1(SyntaxViolation.TabOrNewlineIgnored)
                }
            }
            return Input(chars = input.rustChars())
        }

        public fun newTrimC0ControlAndSpace(originalInput: String, vfn: (SyntaxViolation) -> Unit?): Input {
            val input = originalInput.trimMatches(::c0ControlOrSpace)
            if (vfn != null) {
                val vfn1 = vfn
                if (input.length < originalInput.length) {
                    vfn1(SyntaxViolation.C0SpaceIgnored)
                }
                if (input.rustChars().any(::asciiTabOrNewLine)) {
                    vfn1(SyntaxViolation.TabOrNewlineIgnored)
                }
            }
            return Input(chars = input.rustChars())
        }
    }
}

public interface Pattern {
    public fun splitPrefix(input: Input): Boolean
}

public fun Char.splitPrefix(input: Input): Boolean = input.next() == this

public fun String.splitPrefix(input: Input): Boolean {
    for (c in this.rustChars()) {
        if (input.next() != c) {
            return false
        }
    }
    return true
}

public fun ((Char) -> Boolean).splitPrefix(input: Input): Boolean = (input.next()?.let(this) ?: false)

public open class Parser(
    public var serialization: RustAllocString,
    public var baseUrl: Url?,
    public var queryEncodingOverride: EncodingOverride,
    public var violationFn: (SyntaxViolation) -> Unit?,
    public var context: Context,
) {
    public open fun logViolation(v: SyntaxViolation) {
        when (val matchVal = this.violationFn) {
            null -> {}
            else -> {
                val f = matchVal
                f(v)
            }
        }
    }

    public open fun logViolationIf(v: SyntaxViolation, test: () -> Boolean) {
        when (val matchVal = this.violationFn) {
            null -> {}
            else -> {
                val f = matchVal
                if (test()) {
                    f(v)
                }
            }
        }
    }

    /**
     * https://url.spec.whatwg.org/#concept-basic-url-parser
     */
    public open fun parseUrl(input: String): ParseResult<Url> {
        val input1 = Input.newTrimC0ControlAndSpace(input.asStr(), this.violationFn)
        when (val matchVal = this.parseScheme(input1.clone())) {
            is Result.Ok -> {
                val remaining = matchVal.okValue()
                return this.parseWithScheme(remaining)
            }
            else -> {}
        }
        // No-scheme state
        return when (val matchVal1 = this.baseUrl) {
            null -> {
                Result.Err(ParseError.RelativeUrlWithoutBase)
            }
            else -> {
                val baseUrl = matchVal1
                if (input1.startsWith('#')) {
                    this.fragmentOnly(baseUrl, input1)
                } else if (baseUrl.cannotBeABase()) {
                    Result.Err(ParseError.RelativeUrlWithCannotBeABaseBase)
                } else {
                    val schemeType = SchemeType.from(baseUrl.scheme())
                    if (schemeType.isFile()) {
                        this.parseFile(input1, schemeType, baseUrl)
                    } else {
                        this.parseRelative(input1, schemeType, baseUrl)
                    }
                }
            }
        }
    }

    public open fun parseScheme(input: Input): Result<Input, Unit> {
        // startsWith will also fail for empty strings so we can skip that comparison for perf
        if (!input.startsWith(::asciiAlpha, { wArg0, wArg1 -> (wArg0::invoke).splitPrefix(wArg1) })) {
            return Result.Err<Input, Unit>(Unit)
        }
        check(this.serialization.isEmpty())
        while (true) {
            val matchVal = input.next()
            if (matchVal == null) break
            val c = matchVal
            when (c) {
                in 'a'..'z', in '0'..'9', '+', '-', '.' -> { this.serialization.push(c) }
                in 'A'..'Z' -> this.serialization.push(c.toAsciiLowercase())
                ':' -> { return Result.Ok<Input, Unit>(input) }
                else -> {
                    this.serialization.clear()
                    return Result.Err<Input, Unit>(Unit)
                }
            }
        }
        // EOF before ':'
        return if (this.context == Context.Setter) {
            Result.Ok<Input, Unit>(input)
        } else {
            this.serialization.clear()
            Result.Err<Input, Unit>(Unit)
        }
    }

    public open fun parseWithScheme(input: Input): ParseResult<Url> {
        val schemeEnd = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val schemeType = SchemeType.from(this.serialization)
        this.serialization.push(':')
        return when (schemeType) {
            SchemeType.File -> {
                this.logViolationIf(ExpectedFileDoubleSlash, { !input.startsWith("//", { wArg0, wArg1 -> wArg0.splitPrefix(wArg1) }) })
                val baseFileUrl =
                    this.baseUrl?.let({ base ->
                        if (base.scheme() == "file") {
                            base
                        } else {
                            null
                        }
                    })
                this.serialization.clear()
                this.parseFile(input, schemeType, baseFileUrl)
            }
            SchemeType.SpecialNotFile -> {
                // special relative or authority state
                val (slashesCount, remaining) =
                    input.countMatching({ c -> when (c) {
                        '/', '\\' -> true
                        else -> false
                    } })
                when (val matchVal = this.baseUrl) {
                    null -> {}
                    else -> {
                        val baseUrl = matchVal
                        if (slashesCount < 2u && baseUrl.scheme() == this.serialization[0 until schemeEnd.toInt()]) {
                            // "Cannot-be-a-base" URLs only happen with "not special" schemes.
                            check(!baseUrl.cannotBeABase())
                            this.serialization.clear()
                            return this.parseRelative(input, schemeType, baseUrl)
                        }
                    }
                }
                // special authority slashes state
                this.logViolationIf(ExpectedDoubleSlash, {
                    input.clone().takeWhile({ c -> when (c) {
                        '/', '\\' -> true
                        else -> false
                    } }).collect<RustAllocString>() != "//"
                })
                this.afterDoubleSlash(remaining, schemeType, schemeEnd)
            }
            SchemeType.NotSpecial -> this.parseNonSpecial(input, schemeType, schemeEnd)
        }
    }

    /**
     * Scheme other than file, http, https, ws, ws, ftp.
     */
    public open fun parseNonSpecial(input: Input, schemeType: SchemeType, schemeEnd: UInt): ParseResult<Url> {
        // path or authority state (
        when (val matchVal = input.splitPrefix("//", { wArg0, wArg1 -> wArg0.splitPrefix(wArg1) })) {
            null -> {}
            else -> {
                val input1 = matchVal
                return this.afterDoubleSlash(input1, schemeType, schemeEnd)
            }
        }
        // Anarchist URL (no authority)
        val pathStart = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val usernameEnd = pathStart
        val hostStart = pathStart
        val hostEnd = pathStart
        val host = HostInternal.None
        val port = null
        val remaining =
            when (val matchVal1 = input.splitPrefix('/')) {
                null -> {
                    this.parseCannotBeABasePath(input)
                }
                else -> {
                    val input2 = matchVal1
                    this.serialization.push('/')
                    this.parsePath(schemeType, RustMutableReference(allocateNativeCell(false, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), pathStart.toInt(), input2)
                }
            }
        return this.withQueryAndFragment(schemeType, schemeEnd, usernameEnd, hostStart, hostEnd, host, port, pathStart, remaining)
    }

    public open fun parseFile(input: Input, schemeType: SchemeType, baseFileUrl: Url?): ParseResult<Url> {
        // file state
        check(this.serialization.isEmpty())
        val (firstChar, inputAfterFirstChar) = input.splitFirst()
        if (when (firstChar) {
            '/' -> true
            '\\' -> true
            else -> false
        }) {
            this.logViolationIf(SyntaxViolation.Backslash, { firstChar == '\\' })
            // file slash state
            val (nextChar, inputAfterNextChar) = inputAfterFirstChar.splitFirst()
            if (when (nextChar) {
                '/' -> true
                '\\' -> true
                else -> false
            }) {
                this.logViolationIf(Backslash, { nextChar == '\\' })
                // file host state
                this.serialization.pushStr("file://")
                val schemeEnd = "file".length.toUInt()
                val hostStart = ("file://").length.toUInt()
                var (pathStart, host, remaining) = when (val tryResult = this.parseFileHost(inputAfterNextChar)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                var hostEnd = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                var hasHost =
                    !when (host) {
                        HostInternal.None -> true
                        else -> false
                    }
                val remaining1 =
                    if (pathStart) {
                        this.parsePathStart(SchemeType.File, hasHost, remaining)
                    } else {
                        val pathStart1 = this.serialization.len()
                        this.serialization.push('/')
                        this.parsePath(SchemeType.File, hasHost, pathStart1, remaining)
                    }
                // For file URLs that have a host and whose path starts
                // with the windows drive letter we just remove the host.
                if (!hasHost) {
                    this.serialization.drain(run { val rStart: Int = hostStart.toInt(); val rEnd: Int = hostEnd.toInt(); object : RangeBounds<Int> { override fun startBound(): Bound<Int> = Bound.Included(rStart); override fun endBound(): Bound<Int> = Bound.Excluded(rEnd) } })
                    hostEnd = hostStart
                    host = HostInternal.None
                }
                val (queryStart, fragmentStart) = when (val tryResult = this.parseQueryAndFragment(schemeType, schemeEnd, remaining1)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                return Result.Ok(Url(serialization = this.serialization.asStr(), schemeEnd = schemeEnd, usernameEnd = hostStart, hostStart = hostStart, hostEnd = hostEnd, host = host, port = null, pathStart = hostEnd, queryStart = queryStart, fragmentStart = fragmentStart))
            } else {
                this.serialization.pushStr("file://")
                val schemeEnd1 = "file".length.toUInt()
                val hostStart1 = ("file://").length
                var hostEnd1 = hostStart1
                var host1: HostInternal = HostInternal.None
                if (!startsWithWindowsDriveLetterSegment(inputAfterFirstChar)) {
                    if (baseFileUrl != null) {
                        val baseUrl = baseFileUrl
                        val firstSegment = baseUrl.pathSegments()!!.next()!!
                        if (isNormalizedWindowsDriveLetter(firstSegment)) {
                            this.serialization.push('/')
                            this.serialization.pushStr(firstSegment)
                        } else when (val matchVal = baseUrl.hostStr()) {
                            null -> {}
                            else -> {
                                val hostStr = matchVal
                                this.serialization.pushStr(hostStr.asStr())
                                hostEnd1 = this.serialization.len()
                                host1 = baseUrl.host
                            }
                        }
                    }
                }
                // If c is the EOF code point, U+002F (/), U+005C (\), U+003F (?), or U+0023 (#), then decrease pointer by one
                val parsePathInput =
                    if (firstChar != null) {
                        val c = firstChar
                        if (c == '/' || c == '\\' || c == '?' || c == '#') {
                            input
                        } else {
                            inputAfterFirstChar
                        }
                    } else {
                        inputAfterFirstChar
                    }
                val remaining2 = this.parsePath(SchemeType.File, RustMutableReference(allocateNativeCell(false, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), hostEnd1, parsePathInput)
                val hostStart2 = hostStart1.toUInt()
                val (queryStart1, fragmentStart1) = when (val tryResult = this.parseQueryAndFragment(schemeType, schemeEnd1, remaining2)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                val hostEnd2 = hostEnd1.toUInt()
                return Result.Ok(Url(serialization = this.serialization.asStr(), schemeEnd = schemeEnd1, usernameEnd = hostStart2, hostStart = hostStart2, hostEnd = hostEnd2, host = host1, port = null, pathStart = hostEnd2, queryStart = queryStart1, fragmentStart = fragmentStart1))
            }
        }
        return if (baseFileUrl != null) {
            val baseUrl1 = baseFileUrl
            when (firstChar) {
                null -> {
                    // Copy everything except the fragment
                    val beforeFragment =
                        when (val matchVal1 = baseUrl1.fragmentStart) {
                            null -> baseUrl1.serialization
                            else -> {
                                val i = matchVal1
                                baseUrl1.serialization[0 until i.toInt()]
                            }
                        }
                    this.serialization.pushStr(beforeFragment.asStr())
                    Result.Ok(baseUrl1.let { structBase0 -> Url(serialization = this.serialization.asStr(), schemeEnd = structBase0.schemeEnd, usernameEnd = structBase0.usernameEnd, hostStart = structBase0.hostStart, hostEnd = structBase0.hostEnd, host = structBase0.host, port = structBase0.port, pathStart = structBase0.pathStart, queryStart = structBase0.queryStart, fragmentStart = null) })
                }
                '?' -> {
                    // Copy everything up to the query string
                    val beforeQuery =
                        run {
                            val matchVal2 = Pair(baseUrl1.queryStart, baseUrl1.fragmentStart)
                            when {
                                matchVal2.first == null && matchVal2.second == null -> baseUrl1.serialization
                                matchVal2.first != null -> {
                                    val i1 = matchVal2.first!!
                                    baseUrl1.slice(0u until i1)
                                }
                                else -> {
                                    val i2 = matchVal2.second!!
                                    baseUrl1.slice(0u until i2)
                                }
                            }
                        }
                    this.serialization.pushStr(beforeQuery.asStr())
                    val (queryStart2, fragmentStart2) = when (val tryResult = this.parseQueryAndFragment(schemeType, baseUrl1.schemeEnd, input)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                    Result.Ok(baseUrl1.let { structBase1 -> Url(serialization = this.serialization.asStr(), schemeEnd = structBase1.schemeEnd, usernameEnd = structBase1.usernameEnd, hostStart = structBase1.hostStart, hostEnd = structBase1.hostEnd, host = structBase1.host, port = structBase1.port, pathStart = structBase1.pathStart, queryStart = queryStart2, fragmentStart = fragmentStart2) })
                }
                '#' -> this.fragmentOnly(baseUrl1, input)
                else -> {
                    if (!startsWithWindowsDriveLetterSegment(input)) {
                        val beforeQuery1 =
                            run {
                                val matchVal3 = Pair(baseUrl1.queryStart, baseUrl1.fragmentStart)
                                when {
                                    matchVal3.first == null && matchVal3.second == null -> baseUrl1.serialization
                                    matchVal3.first != null -> {
                                        val i3 = matchVal3.first!!
                                        baseUrl1.slice(0u until i3)
                                    }
                                    else -> {
                                        val i4 = matchVal3.second!!
                                        baseUrl1.slice(0u until i4)
                                    }
                                }
                            }
                        this.serialization.pushStr(beforeQuery1.asStr())
                        this.shortenPath(SchemeType.File, baseUrl1.pathStart.toInt())
                        val remaining3 = this.parsePath(SchemeType.File, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), baseUrl1.pathStart.toInt(), input)
                        this.withQueryAndFragment(SchemeType.File, baseUrl1.schemeEnd, baseUrl1.usernameEnd, baseUrl1.hostStart, baseUrl1.hostEnd, baseUrl1.host, baseUrl1.port, baseUrl1.pathStart, remaining3)
                    } else {
                        this.serialization.pushStr("file:///")
                        val schemeEnd2 = "file".length.toUInt()
                        val pathStart2 = ("file://").length
                        val remaining4 = this.parsePath(SchemeType.File, RustMutableReference(allocateNativeCell(false, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), pathStart2, input)
                        val (queryStart3, fragmentStart3) = when (val tryResult = this.parseQueryAndFragment(SchemeType.File, schemeEnd2, remaining4)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                        val pathStart3 = pathStart2.toUInt()
                        Result.Ok(Url(serialization = this.serialization.asStr(), schemeEnd = schemeEnd2, usernameEnd = pathStart3, hostStart = pathStart3, hostEnd = pathStart3, host = HostInternal.None, port = null, pathStart = pathStart3, queryStart = queryStart3, fragmentStart = fragmentStart3))
                    }
                }
            }
        } else {
            this.serialization.pushStr("file:///")
            val schemeEnd3 = "file".length.toUInt()
            val pathStart4 = ("file://").length
            val remaining5 = this.parsePath(SchemeType.File, RustMutableReference(allocateNativeCell(false, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), pathStart4, input)
            val (queryStart4, fragmentStart4) = when (val tryResult = this.parseQueryAndFragment(SchemeType.File, schemeEnd3, remaining5)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
            val pathStart5 = pathStart4.toUInt()
            Result.Ok(Url(serialization = this.serialization.asStr(), schemeEnd = schemeEnd3, usernameEnd = pathStart5, hostStart = pathStart5, hostEnd = pathStart5, host = HostInternal.None, port = null, pathStart = pathStart5, queryStart = queryStart4, fragmentStart = fragmentStart4))
        }
    }

    public open fun parseRelative(input: Input, schemeType: SchemeType, baseUrl: Url): ParseResult<Url> {
        // relative state
        check(this.serialization.isEmpty())
        val (firstChar, inputAfterFirstChar) = input.splitFirst()
        return when (firstChar) {
            null -> {
                // Copy everything except the fragment
                val beforeFragment =
                    when (val matchVal = baseUrl.fragmentStart) {
                        null -> baseUrl.serialization
                        else -> {
                            val i = matchVal
                            baseUrl.serialization[0 until i.toInt()]
                        }
                    }
                this.serialization.pushStr(beforeFragment.asStr())
                Result.Ok(baseUrl.let { structBase2 -> Url(serialization = this.serialization.asStr(), schemeEnd = structBase2.schemeEnd, usernameEnd = structBase2.usernameEnd, hostStart = structBase2.hostStart, hostEnd = structBase2.hostEnd, host = structBase2.host, port = structBase2.port, pathStart = structBase2.pathStart, queryStart = structBase2.queryStart, fragmentStart = null) })
            }
            '?' -> {
                // Copy everything up to the query string
                val beforeQuery =
                    run {
                        val matchVal1 = Pair(baseUrl.queryStart, baseUrl.fragmentStart)
                        when {
                            matchVal1.first == null && matchVal1.second == null -> baseUrl.serialization
                            matchVal1.first != null -> {
                                val i1 = matchVal1.first!!
                                baseUrl.slice(0u until i1)
                            }
                            else -> {
                                val i2 = matchVal1.second!!
                                baseUrl.slice(0u until i2)
                            }
                        }
                    }
                this.serialization.pushStr(beforeQuery.asStr())
                val (queryStart, fragmentStart) = when (val tryResult = this.parseQueryAndFragment(schemeType, baseUrl.schemeEnd, input)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                Result.Ok(baseUrl.let { structBase3 -> Url(serialization = this.serialization.asStr(), schemeEnd = structBase3.schemeEnd, usernameEnd = structBase3.usernameEnd, hostStart = structBase3.hostStart, hostEnd = structBase3.hostEnd, host = structBase3.host, port = structBase3.port, pathStart = structBase3.pathStart, queryStart = queryStart, fragmentStart = fragmentStart) })
            }
            '#' -> this.fragmentOnly(baseUrl, input)
            '/' -> {
                val (slashesCount, remaining) =
                    input.countMatching({ c -> when (c) {
                        '/', '\\' -> true
                        else -> false
                    } })
                if (slashesCount >= 2u) {
                    this.logViolationIf(SyntaxViolation.ExpectedDoubleSlash, {
                        input.clone().takeWhile({ c -> when (c) {
                            '/', '\\' -> true
                            else -> false
                        } }).collect<RustAllocString>() != "//"
                    })
                    val schemeEnd = baseUrl.schemeEnd
                    check(baseUrl.byteAt(schemeEnd) == 58u.toUByte())
                    this.serialization.pushStr(baseUrl.slice(0u until schemeEnd + 1u).asStr())
                    when (val matchVal2 = input.splitPrefix("//", { wArg0, wArg1 -> wArg0.splitPrefix(wArg1) })) {
                        null -> {}
                        else -> {
                            val afterPrefix = matchVal2
                            return this.afterDoubleSlash(afterPrefix, schemeType, schemeEnd)
                        }
                    }
                    return this.afterDoubleSlash(remaining, schemeType, schemeEnd)
                }
                val pathStart = baseUrl.pathStart
                this.serialization.pushStr(baseUrl.slice(0u until pathStart).asStr())
                this.serialization.push('/')
                val remaining1 = this.parsePath(schemeType, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), pathStart.toInt(), inputAfterFirstChar)
                this.withQueryAndFragment(schemeType, baseUrl.schemeEnd, baseUrl.usernameEnd, baseUrl.hostStart, baseUrl.hostEnd, baseUrl.host, baseUrl.port, baseUrl.pathStart, remaining1)
            }
            '\\' -> {
                val (slashesCount1, remaining2) =
                    input.countMatching({ c -> when (c) {
                        '/', '\\' -> true
                        else -> false
                    } })
                if (slashesCount1 >= 2u) {
                    this.logViolationIf(SyntaxViolation.ExpectedDoubleSlash, {
                        input.clone().takeWhile({ c -> when (c) {
                            '/', '\\' -> true
                            else -> false
                        } }).collect<RustAllocString>() != "//"
                    })
                    val schemeEnd1 = baseUrl.schemeEnd
                    check(baseUrl.byteAt(schemeEnd1) == 58u.toUByte())
                    this.serialization.pushStr(baseUrl.slice(0u until schemeEnd1 + 1u).asStr())
                    when (val matchVal3 = input.splitPrefix("//", { wArg0, wArg1 -> wArg0.splitPrefix(wArg1) })) {
                        null -> {}
                        else -> {
                            val afterPrefix1 = matchVal3
                            return this.afterDoubleSlash(afterPrefix1, schemeType, schemeEnd1)
                        }
                    }
                    return this.afterDoubleSlash(remaining2, schemeType, schemeEnd1)
                }
                val pathStart1 = baseUrl.pathStart
                this.serialization.pushStr(baseUrl.slice(0u until pathStart1).asStr())
                this.serialization.push('/')
                val remaining3 = this.parsePath(schemeType, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), pathStart1.toInt(), inputAfterFirstChar)
                this.withQueryAndFragment(schemeType, baseUrl.schemeEnd, baseUrl.usernameEnd, baseUrl.hostStart, baseUrl.hostEnd, baseUrl.host, baseUrl.port, baseUrl.pathStart, remaining3)
            }
            else -> {
                val beforeQuery1 =
                    run {
                        val matchVal4 = Pair(baseUrl.queryStart, baseUrl.fragmentStart)
                        when {
                            matchVal4.first == null && matchVal4.second == null -> baseUrl.serialization
                            matchVal4.first != null -> {
                                val i3 = matchVal4.first!!
                                baseUrl.slice(0u until i3)
                            }
                            else -> {
                                val i4 = matchVal4.second!!
                                baseUrl.slice(0u until i4)
                            }
                        }
                    }
                this.serialization.pushStr(beforeQuery1.asStr())
                // Note spec says just "remove last entry", not the "pop" algorithm
                this.popPath(schemeType, baseUrl.pathStart.toInt())
                // A special url always has a path.
                // A path always starts with '/'
                if (this.serialization.len() == baseUrl.pathStart.toInt() && (SchemeType.from(baseUrl.scheme()).isSpecial() || !input.isEmpty())) {
                    this.serialization.push('/')
                }
                val remaining5 =
                    run {
                        val matchVal5 = input.splitFirst()
                        when {
                            matchVal5.first != null && matchVal5.first == '/' -> {
                                val remaining4 = matchVal5.second
                                this.parsePath(schemeType, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), baseUrl.pathStart.toInt(), remaining4)
                            }
                            else -> {
                                this.parsePath(schemeType, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), baseUrl.pathStart.toInt(), input)
                            }
                        }
                    }
                this.withQueryAndFragment(schemeType, baseUrl.schemeEnd, baseUrl.usernameEnd, baseUrl.hostStart, baseUrl.hostEnd, baseUrl.host, baseUrl.port, baseUrl.pathStart, remaining5)
            }
        }
    }

    public open fun afterDoubleSlash(input: Input, schemeType: SchemeType, schemeEnd: UInt): ParseResult<Url> {
        this.serialization.push('/')
        this.serialization.push('/')
        // authority state
        val beforeAuthority = this.serialization.len()
        val (usernameEnd, remaining) = when (val tryResult = this.parseUserinfo(input, schemeType)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val hasAuthority = beforeAuthority != this.serialization.len()
        // host state
        val hostStart = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val tupleVal = when (val tryResult = this.parseHostAndPort(remaining, schemeEnd, schemeType)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val hostEnd = tupleVal[0]
        val host = tupleVal[1]
        val port = tupleVal[2]
        val remaining1 = tupleVal[3]
        if (host == HostInternal.None && hasAuthority) {
            return Result.Err(ParseError.EmptyHost)
        }
        // path state
        val pathStart = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val remaining2 = this.parsePathStart(schemeType, RustMutableReference(allocateNativeCell(true, PrimitiveLayouts.BOOL), PrimitiveLayouts.BOOL), remaining1)
        return this.withQueryAndFragment(schemeType, schemeEnd, usernameEnd, hostStart, hostEnd, host, port, pathStart, remaining2)
    }

    /**
     * Return (usernameEnd, remaining)
     */
    public open fun parseUserinfo(input: Input, schemeType: SchemeType): ParseResult<Pair<UInt, Input>> {
        var lastAt = null
        val remaining = input.clone()
        var charCount = 0
        while (true) {
            val matchVal = remaining.next()
            if (matchVal == null) break
            val c = matchVal
            when {
                c == '@' -> {
                    if (lastAt != null) {
                        this.logViolation(SyntaxViolation.UnencodedAtSign)
                    } else {
                        this.logViolation(SyntaxViolation.EmbeddedCredentials)
                    }
                    lastAt = Pair(charCount, remaining.clone())
                }
                c == '/' || c == '?' || c == '#' -> { break }
                c == '\\' && schemeType.isSpecial() -> { break }
                else -> Unit
            }
            charCount += 1
        }
        var (userinfoCharCount, remaining2) =
            when {
                lastAt == null -> { return Result.Ok(Pair(when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }, input)) }
                lastAt != null && lastAt.first == 0 -> {
                    val remaining1 = lastAt.second
                    // Otherwise, if one of the following is true
                    // c is the EOF code point, U+002F (/), U+003F (?), or U+0023 (#)
                    // url is special and c is U+005C (\)
                    // If @ flag is set and buffer is the empty string, validation error, return failure.
                    run {
                        val matchVal1 = remaining1.splitFirst()
                        if (matchVal1.first != null) {
                            val c1 = matchVal1.first!!
                            if (c1 == '/' || c1 == '?' || c1 == '#' || (schemeType.isSpecial() && c1 == '\\')) {
                                return Result.Err(ParseError.EmptyHost)
                            }
                        } else {}
                    }
                    return Result.Ok(Pair(when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }, remaining1))
                }
                else -> {
                    val x = lastAt
                    x
                }
            }
        var usernameEnd = null
        var hasPassword = false
        var hasUsername = false
        while (userinfoCharCount > 0) {
            val (c2, utf8C) = input.nextUtf8()!!
            userinfoCharCount -= 1
            if (c2 == ':' && usernameEnd == null) {
                // Start parsing password
                usernameEnd = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                // We don't add a colon if the password is empty
                if (userinfoCharCount > 0) {
                    this.serialization.push(':')
                    hasPassword = true
                }
            } else {
                if (!hasPassword) {
                    hasUsername = true
                }
                this.checkUrlCodePoint(c2, input)
                this.serialization.extend(utf8PercentEncode(utf8C, USERINFO))
            }
        }
        val usernameEnd1 =
            when (usernameEnd) {
                null -> when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                else -> {
                    val i = usernameEnd
                    i
                }
            }
        if (hasUsername || hasPassword) {
            this.serialization.push('@')
        }
        return Result.Ok(Pair(usernameEnd1, remaining2))
    }

    public open fun parseHostAndPort(input: Input, schemeEnd: UInt, schemeType: SchemeType): ParseResult<List<Any?>> {
        val (host, remaining) = when (val tryResult = Parser.parseHost(input, schemeType)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        this.serialization.pushStr("$host")
        val hostEnd = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        if (host is Host.Domain) {
            val (h) = host
            if (h.isEmpty()) {
                // Port with an empty host
                if (remaining.startsWith(":", { wArg0, wArg1 -> wArg0.splitPrefix(wArg1) })) {
                    return Result.Err(ParseError.EmptyHost)
                }
                if (schemeType.isSpecial()) {
                    return Result.Err(ParseError.EmptyHost)
                }
            }
        }
        val (port2, remaining3) =
            when (val matchVal = remaining.splitPrefix(':')) {
                null -> {
                    Pair(null, remaining)
                }
                else -> {
                    val remaining1 = matchVal
                    val scheme = { defaultPort(this.serialization[0 until schemeEnd.toInt()].asStr()) }
                    val (port, remaining2) = when (val tryResult = Parser.parsePort(remaining1, scheme, this.context)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                    if (port != null) {
                        val port1 = port
                        this.serialization.push(':')
                        val buffer = UByteArray(5) { 0u.toUByte() }
                        val portStr = fastU16ToStr(buffer, port1)
                        this.serialization.pushStr(portStr.asStr())
                    }
                    Pair(port, remaining2)
                }
            }
        return Result.Ok(listOf(hostEnd, host.into(), port2, remaining3))
    }

    public open fun parseFileHost(input: Input): ParseResult<Triple<Boolean, HostInternal, Input>> {
        val hasHost: Boolean
        val (_, hostStr, remaining) = when (val tryResult = Parser.fileHost(input)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        val host1 =
            if (hostStr.isEmpty()) {
                hasHost = false
                HostInternal.None
            } else {
                run {
                    val matchVal = when (val tryResult = Host.parseCow(hostStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
                    when {
                        matchVal is Host.Domain && matchVal.value == "localhost" -> {
                            hasHost = false
                            HostInternal.None
                        }
                        else -> {
                            val host = matchVal
                            this.serialization.pushStr("$host")
                            hasHost = true
                            host.into()
                        }
                    }
                }
            }
        return Result.Ok(Triple(hasHost, host1, remaining))
    }

    public open fun parsePathStart(schemeType: SchemeType, hasHost: RustMutableReference<Boolean>, input: Input): Input {
        val pathStart = this.serialization.len()
        val (maybeC, remaining) = input.splitFirst()
        // If url is special, then:
        if (schemeType.isSpecial()) {
            if (maybeC == '\\') {
                // If c is U+005C (\), validation error.
                this.logViolation(SyntaxViolation.Backslash)
            }
            // A special URL always has a non-empty path.
            if (!this.serialization.asStr().endsWith('/')) {
                this.serialization.push('/')
                // We have already made sure the forward slash is present.
                if (maybeC == '/' || maybeC == '\\') {
                    return this.parsePath(schemeType, hasHost, pathStart, remaining)
                }
            }
            return this.parsePath(schemeType, hasHost, pathStart, input)
        } else if (maybeC == '?' || maybeC == '#') {
            // Otherwise, if state override is not given and c is U+003F (?),
            // set url’s query to the empty string and state to query state.
            // Otherwise, if state override is not given and c is U+0023 (#),
            // set url’s fragment to the empty string and state to fragment state.
            // The query and path states will be handled by the caller.
            return input
        }
        if (maybeC != null && maybeC != '/') {
            this.serialization.push('/')
        }
        // Otherwise, if c is not the EOF code point:
        return this.parsePath(schemeType, hasHost, pathStart, input)
    }

    public open fun parsePath(schemeType: SchemeType, hasHost: RustMutableReference<Boolean>, pathStart: Int, input: Input): Input {
        val hasHost1 = hasHost
        var input1 = input
        // it's much faster to call utf8PercentEncode in bulk
        fun pushPending(serialization: RustAllocString, startStr: String, remainingLen: Int, context: Context, schemeType1: SchemeType) {
            val text = startStr.substring(0 until startStr.length - remainingLen)
            if (text.isEmpty()) {
                return
            }
            if (context == Context.PathSegmentSetter) {
                if (schemeType1.isSpecial()) {
                    serialization.extend(utf8PercentEncode(text, SPECIAL_PATH_SEGMENT))
                } else {
                    serialization.extend(utf8PercentEncode(text, PATH_SEGMENT))
                }
            } else {
                serialization.extend(utf8PercentEncode(text, PATH))
            }
        }
        // Relative path state
        while (true) {
            var segmentStart = this.serialization.len()
            var endsWithSlash = false
            var startStr = input1.chars.asStr()
            while (true) {
                val inputBeforeC = input1.clone()
                // bypass input.next() and manually handle asciiTabOrNewLine
                // in order to encode string slices in bulk
                val c1 =
                    when (val matchVal = input1.chars.next()) {
                        null -> {
                            pushPending(this.serialization, startStr.asStr(), 0, this.context, schemeType)
                            break
                        }
                        else -> {
                            val c = matchVal
                            c
                        }
                    }
                when {
                    true -> {
                        pushPending(this.serialization, startStr.asStr(), inputBeforeC.chars.asStr().length, this.context, schemeType)
                        startStr = input1.chars.asStr()
                    }
                    c1 == '/' && this.context != Context.PathSegmentSetter -> {
                        pushPending(this.serialization, startStr.asStr(), inputBeforeC.chars.asStr().length, this.context, schemeType)
                        this.serialization.push(c1)
                        endsWithSlash = true
                        break
                    }
                    c1 == '\\' && this.context != Context.PathSegmentSetter && schemeType.isSpecial() -> {
                        pushPending(this.serialization, startStr.asStr(), inputBeforeC.chars.asStr().length, this.context, schemeType)
                        this.logViolation(SyntaxViolation.Backslash)
                        this.serialization.push('/')
                        endsWithSlash = true
                        break
                    }
                    (c1 == '?' || c1 == '#') && this.context == Context.UrlParser -> {
                        pushPending(this.serialization, startStr.asStr(), inputBeforeC.chars.asStr().length, this.context, schemeType)
                        input1 = inputBeforeC
                        break
                    }
                    else -> {
                        this.checkUrlCodePoint(c1, input1)
                        if (schemeType.isFile() && this.serialization.len() > pathStart && isNormalizedWindowsDriveLetter(this.serialization[pathStart + 1 until this.serialization.size].asStr())) {
                            pushPending(this.serialization, startStr.asStr(), inputBeforeC.chars.asStr().length, this.context, schemeType)
                            startStr = inputBeforeC.chars.asStr()
                            this.serialization.push('/')
                            segmentStart += 1
                        }
                    }
                }
            }
            val segmentBeforeSlash =
                if (endsWithSlash) {
                    this.serialization[segmentStart until this.serialization.len() - 1]
                } else {
                    this.serialization[segmentStart until this.serialization.len()]
                }
            when (segmentBeforeSlash) {
                // If buffer is a double-dot path segment, shorten url’s path,
                "..", "%2e%2e", "%2e%2E", "%2E%2e", "%2E%2E", "%2e.", "%2E.", ".%2e", ".%2E" -> {
                    check(this.serialization.asBytes()[segmentStart - 1] == 47u.toUByte())
                    this.serialization.truncate(segmentStart)
                    if (this.serialization.asStr().endsWith('/') && Parser.lastSlashCanBeRemoved(this.serialization.asStr(), pathStart)) {
                        this.serialization.pop()
                    }
                    this.shortenPath(schemeType, pathStart)
                    // and then if neither c is U+002F (/), nor url is special and c is U+005C (\), append the empty string to url’s path.
                    if (endsWithSlash && !this.serialization.asStr().endsWith('/')) {
                        this.serialization.push('/')
                    }
                }
                // Otherwise, if buffer is a single-dot path segment and if neither c is U+002F (/),
                // nor url is special and c is U+005C (\), append the empty string to url’s path.
                ".", "%2e", "%2E" -> {
                    this.serialization.truncate(segmentStart)
                    if (!this.serialization.asStr().endsWith('/')) {
                        this.serialization.push('/')
                    }
                }
                else -> {
                    // If url’s scheme is "file", url’s path is empty, and buffer is a Windows drive letter, then
                    if (schemeType.isFile() && segmentStart == pathStart + 1 && isWindowsDriveLetter(segmentBeforeSlash.asStr())) {
                        // Replace the second code point in buffer with U+003A (:).
                        when (val matchVal1 = segmentBeforeSlash.rustChars().next()) {
                            null -> {}
                            else -> {
                                val c2 = matchVal1
                                this.serialization.truncate(segmentStart)
                                this.serialization.push(c2)
                                this.serialization.push(':')
                                if (endsWithSlash) {
                                    this.serialization.push('/')
                                }
                            }
                        }
                        // If url’s host is neither the empty string nor null,
                        // validation error, set url’s host to the empty string.
                        if ((hasHost1).read()) {
                            this.logViolation(SyntaxViolation.FileWithHostAndWindowsDrive)
                            (hasHost1).write(false)
                            // Note account for this in callers
                        }
                    }
                }
            }
            if (!endsWithSlash) {
                break
            }
        }
        if (schemeType.isFile()) {
            // while url’s path’s size is greater than 1
            // and url’s path[0] is the empty string,
            // validation error, remove the first item from url’s path.
            // Note: log violation
            val path = this.serialization.splitOff(pathStart)
            this.serialization.push('/')
            this.serialization.pushStr(path.trimStart('/').asStr())
        }
        return input1
    }

    /**
     * https://url.spec.whatwg.org/#shorten-a-urls-path
     */
    public open fun shortenPath(schemeType: SchemeType, pathStart: Int) {
        // If path is empty, then return.
        if (this.serialization.len() == pathStart) {
            return
        }
        // If url’s scheme is "file", path’s size is 1, and path[0] is a normalized Windows drive letter, then return.
        if (schemeType.isFile() && isNormalizedWindowsDriveLetter(this.serialization[pathStart until this.serialization.size].asStr())) {
            return
        }
        // Remove path’s last item.
        this.popPath(schemeType, pathStart)
    }

    /**
     * https://url.spec.whatwg.org/#pop-a-urls-path
     */
    public open fun popPath(schemeType: SchemeType, pathStart: Int) {
        if (this.serialization.len() > pathStart) {
            val slashPosition = this.serialization[pathStart until this.serialization.size].rfind('/').unwrap()
            // + 1 since rfind returns the position before the slash.
            val segmentStart = pathStart + slashPosition + 1
            // Don’t pop a Windows drive letter
            if (!(schemeType.isFile() && isNormalizedWindowsDriveLetter(this.serialization[segmentStart until this.serialization.size].asStr()))) {
                this.serialization.truncate(segmentStart)
            }
        }
    }

    public open fun parseCannotBeABasePath(input: Input): Input {
        while (true) {
            val inputBeforeC = input.clone()
            run {
                val matchVal = input.nextUtf8()
                when {
                    matchVal != null && matchVal.first == '?' && this.context == Context.UrlParser -> {
                        return inputBeforeC
                    }
                    matchVal != null && matchVal.first == '#' && this.context == Context.UrlParser -> {
                        return inputBeforeC
                    }
                    matchVal != null -> {
                        val c = matchVal.first
                        val utf8C = matchVal.second
                        this.checkUrlCodePoint(c, input)
                        this.serialization.extend(utf8PercentEncode(utf8C, CONTROLS))
                    }
                    else -> { return input }
                }
            }
        }
    }

    public open fun withQueryAndFragment(schemeType: SchemeType, schemeEnd: UInt, usernameEnd: UInt, hostStart: UInt, hostEnd: UInt, host: HostInternal, port: UShort?, pathStart: UInt, remaining: Input): ParseResult<Url> {
        var pathStart1 = pathStart
        // Special case for anarchist URL's with a leading empty path segment
        // This prevents web+demo:/.//not-a-host/ or web+demo:/path/..//not-a-host/,
        // when parsed and then serialized, from ending up as web+demo://not-a-host/
        // (they end up as web+demo:/.//not-a-host/).
        //
        // If url’s host is null, url does not have an opaque path,
        // url’s path’s size is greater than 1, and url’s path[0] is the empty string,
        // then append U+002F (/) followed by U+002E (.) to output.
        val schemeEndAsUsize = schemeEnd.toInt()
        val pathStartAsUsize = pathStart1.toInt()
        if (pathStartAsUsize == schemeEndAsUsize + 1) {
            // Anarchist URL
            if (this.serialization[pathStartAsUsize until this.serialization.size].asStr().startsWith("//")) {
                // Case 1: The base URL did not have an empty path segment, but the resulting one does
                // Insert the "/." prefix
                this.serialization.insertStr(pathStartAsUsize, "/.")
                pathStart1 += 2u
            }
            check(!this.serialization[schemeEndAsUsize until this.serialization.size].asStr().startsWith("://"))
        } else if (pathStartAsUsize == schemeEndAsUsize + 3 && this.serialization[schemeEndAsUsize until pathStartAsUsize] == ":/.") {
            // Anarchist URL with leading empty path segment
            // The base URL has a "/." between the host and the path
            check(this.serialization.asBytes()[pathStartAsUsize] == 47u.toUByte())
            if (this.serialization.asBytes().getOrNull(pathStartAsUsize + 1) != 47u.toUByte()) {
                // Case 2: The base URL had an empty path segment, but the resulting one does not
                // Remove the "/." prefix
                this.serialization.replaceRange(schemeEndAsUsize until pathStartAsUsize, ":")
                pathStart1 -= 2u
            }
            check(!this.serialization[schemeEndAsUsize until this.serialization.size].asStr().startsWith("://"))
        }
        val (queryStart, fragmentStart) = when (val tryResult = this.parseQueryAndFragment(schemeType, schemeEnd, remaining)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        return Result.Ok(Url(serialization = this.serialization.asStr(), schemeEnd = schemeEnd, usernameEnd = usernameEnd, hostStart = hostStart, hostEnd = hostEnd, host = host, port = port, pathStart = pathStart1, queryStart = queryStart, fragmentStart = fragmentStart))
    }

    /**
     * Return (queryStart, fragmentStart)
     */
    public open fun parseQueryAndFragment(schemeType: SchemeType, schemeEnd: UInt, input: Input): ParseResult<Pair<UInt?, UInt?>> {
        var input1 = input
        var queryStart = null
        when (input1.next()) {
            '#' -> {}
            '?' -> {
                queryStart = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
                this.serialization.push('?')
                val remaining = this.parseQuery(schemeType, schemeEnd, input1)
                if (remaining != null) {
                    val remaining1 = remaining
                    input1 = remaining1
                } else {
                    return Result.Ok(Pair(queryStart, null))
                }
            }
            null -> { return Result.Ok(Pair(null, null)) }
            else -> error("Programming error. parse_query_and_fragment() called without ? or #")
        }
        val fragmentStart = when (val tryResult = toU32(this.serialization.len())) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
        this.serialization.push('#')
        this.parseFragment(input1)
        return Result.Ok(Pair(queryStart, fragmentStart))
    }

    public open fun parseQuery(schemeType: SchemeType, schemeEnd: UInt, input: Input): Input? {
        open class QueryPartIter(
            public var isUrlParser: Boolean,
            public var input: Input,
            public var violationFn: (SyntaxViolation) -> Unit?,
        ) : Iterable<Pair<String, Boolean>> {
            override fun iterator(): Iterator<Pair<String, Boolean>> = object : AbstractIterator<Pair<String, Boolean>>() {
                override fun computeNext() {
                    when (val v = this@QueryPartIter.next()) {
                        null -> done()
                        else -> setNext(v)
                    }
                }
            }

            public open fun next(): Pair<String, Boolean>? {
                val start = this.input.chars.asStr()
                // bypass self.input.next() in order to get string slices
                // which are faster to operate on
                while (true) {
                    val matchVal = this.input.chars.next()
                    if (matchVal == null) break
                    val c = matchVal
                    when {
                        true -> {
                            return Pair(start.substring(0 until start.length - this.input.chars.asStr().length - 1), false)
                        }
                        c == '#' && this.isUrlParser -> {
                            return Pair(start.substring(0 until start.length - this.input.chars.asStr().length - 1), true)
                        }
                        else -> {
                            val c1 = c
                            when (val matchVal1 = this.violationFn) {
                                null -> {}
                                else -> {
                                    val vfn = matchVal1
                                    checkUrlCodePoint(vfn, c1, this.input)
                                }
                            }
                        }
                    }
                }
                return if (start.isEmpty()) {
                    null
                } else {
                    Pair(start, false)
                }
            }
        }
        val partIter = QueryPartIter(isUrlParser = this.context == Context.UrlParser, input = input, violationFn = this.violationFn)
        val set =
            if (schemeType.isSpecial()) {
                SPECIAL_QUERY
            } else {
                QUERY
            }
        val queryEncodingOverride =
            this.queryEncodingOverride.filter({
                when (this.serialization[0 until schemeEnd.toInt()]) {
                    "http", "https", "file", "ftp" -> true
                    else -> false
                }
            })
        while (true) {
            val matchVal = partIter.next()
            if (matchVal == null) break
            val part = matchVal.first
            val isFinished = matchVal.second
            when (queryEncodingOverride) {
                null -> this.serialization.extend(percentEncode(part.encodeToByteArray().map { it.toUByte() }, set))
                // slightly faster to be repetitive and not convert text to Cow
                else -> {
                    val o = queryEncodingOverride
                    this.serialization.extend(percentEncode(o(part), set))
                }
            }
            if (isFinished) {
                return partIter.input
            }
        }
        return null
    }

    public open fun fragmentOnly(baseUrl: Url, input: Input): ParseResult<Url> {
        val beforeFragment =
            when (val matchVal = baseUrl.fragmentStart) {
                null -> baseUrl.serialization
                else -> {
                    val i = matchVal
                    baseUrl.slice(0u until i)
                }
            }
        check(this.serialization.isEmpty())
        this.serialization.reserve(beforeFragment.length + input.chars.asStr().length)
        this.serialization.pushStr(beforeFragment.asStr())
        this.serialization.push('#')
        val next = input.next()
        check(next == '#')
        this.parseFragment(input)
        return Result.Ok(baseUrl.let { structBase4 -> Url(serialization = this.serialization.asStr(), schemeEnd = structBase4.schemeEnd, usernameEnd = structBase4.usernameEnd, hostStart = structBase4.hostStart, hostEnd = structBase4.hostEnd, host = structBase4.host, port = structBase4.port, pathStart = structBase4.pathStart, queryStart = structBase4.queryStart, fragmentStart = when (val tryResult = toU32(beforeFragment.length)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }) })
    }

    public open fun parseFragment(input: Input) {
        open class FragmentPartIter(
            public var input: Input,
            public var violationFn: (SyntaxViolation) -> Unit?,
        ) : Iterable<String> {
            override fun iterator(): Iterator<String> = object : AbstractIterator<String>() {
                override fun computeNext() {
                    when (val v = this@FragmentPartIter.next()) {
                        null -> done()
                        else -> setNext(v)
                    }
                }
            }

            public open fun next(): String? {
                val start = this.input.chars.asStr()
                // bypass self.input.next() in order to get string slices
                // which are faster to operate on
                while (true) {
                    val matchVal = this.input.chars.next()
                    if (matchVal == null) break
                    val c = matchVal
                    when (c) {
                        else -> {
                            return start.substring(0 until start.length - this.input.chars.asStr().length - 1).asStr()
                        }
                        '\u0000' -> {
                            when (val matchVal1 = this.violationFn) {
                                null -> {}
                                else -> {
                                    val vfn = matchVal1
                                    vfn(SyntaxViolation.NullInFragment)
                                }
                            }
                        }
                        else -> {
                            val c1 = c
                            when (val matchVal2 = this.violationFn) {
                                null -> {}
                                else -> {
                                    val vfn1 = matchVal2
                                    checkUrlCodePoint(vfn1, c1, this.input)
                                }
                            }
                        }
                    }
                }
                return (if (start.isEmpty()) {
                    null
                } else {
                    start
                }).asStr()
            }
        }
        val partIter = FragmentPartIter(input = input, violationFn = this.violationFn)
        for (part in partIter) {
            this.serialization.extend(utf8PercentEncode(part, FRAGMENT))
        }
    }

    public open fun checkUrlCodePoint(c: Char, input: Input) {
        when (val matchVal = this.violationFn) {
            null -> {}
            else -> {
                val vfn = matchVal
                io.github.kotlinmania.url.parser.checkUrlCodePoint(vfn, c, input)
            }
        }
    }

    public companion object {
        public fun forSetter(serialization: RustAllocString): Parser = Parser(serialization = serialization, baseUrl = null, queryEncodingOverride = null, violationFn = null, context = Context.Setter)

        public fun parseHost(input: Input, schemeType: SchemeType): ParseResult<Pair<Host<String>, Input>> {
            if (schemeType.isFile()) {
                return Parser.getFileHost(input)
            }
            // Undo the Input abstraction here to avoid allocating in the common case
            // where the host part of the input does not contain any tab or newline
            val inputStr = input.chars.asStr()
            var insideSquareBrackets = false
            var hasIgnoredChars = false
            var nonIgnoredChars = 0
            var bytes = 0
            for (c in inputStr.rustChars()) {
                when {
                    c == ':' && !insideSquareBrackets -> { break }
                    c == '\\' && schemeType.isSpecial() -> { break }
                    c == '/' || c == '?' || c == '#' -> { break }
                    true -> {
                        hasIgnoredChars = true
                    }
                    c == '[' -> {
                        insideSquareBrackets = true
                        nonIgnoredChars += 1
                    }
                    c == ']' -> {
                        insideSquareBrackets = false
                        nonIgnoredChars += 1
                    }
                    else -> nonIgnoredChars += 1
                }
                bytes += c.lenUtf8()
            }
            val hostStr: Cow
            run {
                val hostInput = input.byRef().take(nonIgnoredChars)
                if (hasIgnoredChars) {
                    hostStr = hostInput.collect()
                } else {
                    for (unused in hostInput) {}
                    hostStr = inputStr.substring(0 until bytes)
                }
            }
            if (schemeType == SchemeType.SpecialNotFile && hostStr.isEmpty()) {
                return Result.Err(ParseError.EmptyHost)
            }
            if (!schemeType.isSpecial()) {
                val host = when (val tryResult = Host.parseOpaqueCow(hostStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
                return Result.Ok(Pair(host, input))
            }
            val host1 = when (val tryResult = Host.parseCow(hostStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
            return Result.Ok(Pair(host1, input))
        }

        public fun getFileHost(input: Input): ParseResult<Pair<Host<String>, Input>> {
            val (_, hostStr, remaining) = when (val tryResult = Parser.fileHost(input)) { is Result.Ok<*, *> -> tryResult.okValue(); is Result.Err<*, *> -> return Result.Err(tryResult.errValue()); else -> error("Unexpected Result variant: $tryResult") }
            val host =
                run {
                    val matchVal = when (val tryResult = Host.parse(hostStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
                    when {
                        matchVal is Host.Domain && matchVal.value == "localhost" -> Host.Domain("")
                        matchVal is Host.Domain -> {
                            val (s) = matchVal
                            Host.Domain(s)
                        }
                        matchVal is Host.Ipv4 -> {
                            val (ip) = matchVal
                            Host.Ipv4(ip)
                        }
                        matchVal is Host.Ipv6 -> {
                            val (ip1) = matchVal
                            Host.Ipv6(ip1)
                        }
                        else -> error("unreachable")
                    }
                }
            return Result.Ok(Pair(host, remaining))
        }

        public fun fileHost(input: Input): ParseResult<Triple<Boolean, String, Input>> {
            // Undo the Input abstraction here to avoid allocating in the common case
            // where the host part of the input does not contain any tab or newline
            val inputStr = input.chars.asStr()
            var hasIgnoredChars = false
            var nonIgnoredChars = 0
            var bytes = 0
            for (c in inputStr.rustChars()) {
                when (c) {
                    '/', '\\', '?', '#' -> { break }
                    else -> hasIgnoredChars = true
                    else -> nonIgnoredChars += 1
                }
                bytes += c.lenUtf8()
            }
            val hostStr: Cow
            val remaining = input.clone()
            run {
                val hostInput = remaining.byRef().take(nonIgnoredChars)
                if (hasIgnoredChars) {
                    hostStr = hostInput.collect()
                } else {
                    for (unused in hostInput) {}
                    hostStr = inputStr.substring(0 until bytes)
                }
            }
            if (isWindowsDriveLetter(hostStr)) {
                return Result.Ok(Triple(false, "", input))
            }
            return Result.Ok(Triple(true, hostStr, remaining))
        }

        public fun parsePort(input: Input, defaultPort: () -> UShort?, context: Context): ParseResult<Pair<UShort?, Input>> {
            var input1 = input
            var port: UInt = 0u
            var hasAnyDigit = false
            while (true) {
                val matchVal = input1.splitFirst()
                if (!(matchVal.first != null)) break
                val c = matchVal.first!!
                val remaining = matchVal.second
                when (val matchVal1 = c.toDigit(10u)) {
                    null -> {
                        if (context == Context.UrlParser &&
                            !when (c) {
                                '/', '\\', '?', '#' -> true
                                else -> false
                            }) {
                            return Result.Err(ParseError.InvalidPort)
                        } else {
                            break
                        }
                    }
                    else -> {
                        val digit = matchVal1
                        port = port * 10u + digit
                        if (port > UShort.MAX_VALUE.toUInt()) {
                            return Result.Err(ParseError.InvalidPort)
                        }
                        hasAnyDigit = true
                    }
                }
                input1 = remaining
            }
            if (!hasAnyDigit && context == Context.Setter && !input1.isEmpty()) {
                return Result.Err(ParseError.InvalidPort)
            }
            var optPort: UShort? = port.toUShort()
            if (!hasAnyDigit || optPort == defaultPort()) {
                optPort = null
            }
            return Result.Ok(Pair(optPort, input1))
        }

        public fun lastSlashCanBeRemoved(serialization: String, pathStart: Int): Boolean {
            val urlBeforeSegment = serialization.substring(0 until serialization.length - 1)
            return when (val matchVal = urlBeforeSegment.rfind('/')) {
                null -> {
                    false
                }
                else -> {
                    val segmentBeforeStart = matchVal
                    // Do not remove the root slash
                    segmentBeforeStart >= pathStart && !pathStartsWithWindowsDriveLetter(serialization.substring(segmentBeforeStart).asStr())
                }
            }
        }
    }
}

public sealed class Context {
    public data object UrlParser : Context()
    public data object Setter : Context()
    public data object PathSegmentSetter : Context()

    public fun rustEquals(other: Context): Boolean = this == other

    private fun kmDiscriminant(): Int =
        when (this) {
        UrlParser -> 0
        Setter -> 1
        PathSegmentSetter -> 2
        }

    public fun toByte(): Byte = kmDiscriminant().toByte()

    public fun toUByte(): UByte = kmDiscriminant().toUByte()

    public fun toShort(): Short = kmDiscriminant().toShort()

    public fun toUShort(): UShort = kmDiscriminant().toUShort()

    public fun toInt(): Int = kmDiscriminant()

    public fun toUInt(): UInt = kmDiscriminant().toUInt()

    public fun toLong(): Long = kmDiscriminant().toLong()

    public fun toULong(): ULong = kmDiscriminant().toULong()
}

internal fun checkUrlCodePoint(vfn: (SyntaxViolation) -> Unit, c: Char, input: Input) {
    if (c == '%') {
        val input1 = input.clone()
        if (!run {
            val matchVal = Pair(input1.next(), input1.next())
            when {
                matchVal.first != null && matchVal.second != null && matchVal.first!!.isAsciiHexdigit() && matchVal.second!!.isAsciiHexdigit() -> true
                else -> false
            }
        }) {
            vfn(SyntaxViolation.PercentDecode)
        }
    } else if (!isUrlCodePoint(c)) {
        vfn(SyntaxViolation.NonUrlCodePoint)
    }
}

// Non URL code points:
// U+0000 to U+0020 (space)
// " # % < > [ \ ] ^ ` ( | )
// U+007F to U+009F
// surrogates
// U+FDD0 to U+FDEF
// Last two of each plane: U+__FFFE to U+__FFFF for __ in 00 to 10 hex
internal fun isUrlCodePoint(c: Char): Boolean =
    when (c) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9', '!', '$', '&', '\'', '(', ')', '*', '+', ',', '-', '.', '/', ':', ';', '=', '?', '@', '_', '~', in '\u00a0'..'\ud7ff', in '\ue000'..'\ufdcf', in '\ufdf0'..'\ufffd', in 0x10000..0x1fffd, in 0x20000..0x2fffd, in 0x30000..0x3fffd, in 0x40000..0x4fffd, in 0x50000..0x5fffd, in 0x60000..0x6fffd, in 0x70000..0x7fffd, in 0x80000..0x8fffd, in 0x90000..0x9fffd, in 0xa0000..0xafffd, in 0xb0000..0xbfffd, in 0xc0000..0xcfffd, in 0xd0000..0xdfffd, in 0xe1000..0xefffd, in 0xf0000..0xffffd, in 0x100000..0x10fffd -> true
        else -> false
    }

/**
 * https://url.spec.whatwg.org/#c0-controls-and-space
 */
internal fun c0ControlOrSpace(ch: Char): Boolean {
    return ch <= ' '
    // U+0000 to U+0020
}

/**
 * https://infra.spec.whatwg.org/#ascii-tab-or-newline
 */
internal fun asciiTabOrNewLine(ch: Char): Boolean =
    when (ch) {
        else -> true
        else -> false
    }

/**
 * https://url.spec.whatwg.org/#ascii-alpha
 */
public fun asciiAlpha(ch: Char): Boolean = ch.isAsciiAlphabetic()

public fun toU32(i: Int): ParseResult<UInt> =
    if (i <= UInt.MAX_VALUE.toInt()) {
        Result.Ok<UInt, ParseError>(i.toUInt())
    } else {
        Result.Err<UInt, ParseError>(ParseError.Overflow)
    }

internal fun isNormalizedWindowsDriveLetter(segment: String): Boolean = isWindowsDriveLetter(segment.asStr()) && segment.encodeToByteArray().map { it.toUByte() }[1] == 58u.toUByte()

/**
 * Whether the scheme is file:, the path has a single segment, and that segment
 * is a Windows drive letter
 */
public fun isWindowsDriveLetter(segment: String): Boolean = segment.length == 2 && startsWithWindowsDriveLetter(segment.asStr())

/**
 * Whether path starts with a root slash
 * and a windows drive letter eg: "/c:" or "/a:/"
 */
internal fun pathStartsWithWindowsDriveLetter(s: String): Boolean =
    when (val matchVal = s.encodeToByteArray().map { it.toUByte() }.first()) {
        null -> {
            false
        }
        else -> {
            val c = matchVal
            when (c) {
                47u.toUByte(), 92u.toUByte(), 63u.toUByte(), 35u.toUByte() -> true
                else -> false
            } && startsWithWindowsDriveLetter(s.substring(1).asStr())
        }
    }

internal fun startsWithWindowsDriveLetter(s: String): Boolean =
    s.length >= 2 && asciiAlpha((s.encodeToByteArray().map { it.toUByte() }[0]).toInt().toChar()) &&
        when (s.encodeToByteArray().map { it.toUByte() }[1]) {
            58u.toUByte(), 124u.toUByte() -> true
            else -> false
        } &&
        (s.length == 2 ||
            when (s.encodeToByteArray().map { it.toUByte() }[2]) {
                47u.toUByte(), 92u.toUByte(), 63u.toUByte(), 35u.toUByte() -> true
                else -> false
            })

/**
 * https://url.spec.whatwg.org/#start-with-a-windows-drive-letter
 */
internal fun startsWithWindowsDriveLetterSegment(input: Input): Boolean {
    val input1 = input.clone()
    return run {
        val matchVal = Triple(input1.next(), input1.next(), input1.next())
        when {
            // its first two code points are a Windows drive letter
            // its third code point is U+002F (/), U+005C (\), U+003F (?), or U+0023 (#).
            matchVal.first != null && matchVal.second != null && matchVal.third != null && asciiAlpha(matchVal.first!!) &&
                when (matchVal.second!!) {
                    ':', '|' -> true
                    else -> false
                } &&
                when (matchVal.third!!) {
                    '/', '\\', '?', '#' -> true
                    else -> false
                } -> {
                true
            }
            // its first two code points are a Windows drive letter
            // its length is 2
            matchVal.first != null && matchVal.second != null && matchVal.third == null && asciiAlpha(matchVal.first!!) &&
                when (matchVal.second!!) {
                    ':', '|' -> true
                    else -> false
                } -> true
            else -> false
        }
    }
}

internal fun fastU16ToStr(buffer: UByteArray, value: UShort): String {
    var value1 = value
    var index = buffer.size
    while (true) {
        index -= 1
        buffer[index] = (48u.toUByte() + (value1 % 10u.toUShort()).toUByte()).toUByte()
        value1 /= 10u.toUShort()
        if (value1 == 0u.toUShort()) {
            break
        }
    }
    // SAFETY: we know the values in the buffer from the
    // current index on will be a number
    return fromUtf8Unchecked(((buffer).sliceArray(index until buffer.size)).asList())
}
