package io.github.kotlinmania.url

import io.github.kotlinmania.formurlencoded.EncodingOverride
import io.github.kotlinmania.formurlencoded.Parse
import io.github.kotlinmania.formurlencoded.Serializer
import io.github.kotlinmania.formurlencoded.Target
import io.github.kotlinmania.formurlencoded.parse
import io.github.kotlinmania.percentencoding.utf8PercentEncode
import io.github.kotlinmania.rustlang.alloc.io.util.Split
import io.github.kotlinmania.rustlang.alloc.io.util.split
import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiAlphabetic
import io.github.kotlinmania.rustlang.core.cmp.Ordering
import io.github.kotlinmania.rustlang.core.cmp.Ordering.Equal
import io.github.kotlinmania.rustlang.core.cmp.Ordering.Greater
import io.github.kotlinmania.rustlang.core.cmp.Ordering.Less
import io.github.kotlinmania.rustlang.core.cmp.cmp
import io.github.kotlinmania.rustlang.core.convert.AsRef
import io.github.kotlinmania.rustlang.core.fmt.DebugStruct
import io.github.kotlinmania.rustlang.core.mem.AddressableLocal
import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
import io.github.kotlinmania.rustlang.core.mem.RustMutableReference
import io.github.kotlinmania.rustlang.core.mem.allocateNativeCell
import io.github.kotlinmania.rustlang.core.mem.get
import io.github.kotlinmania.rustlang.core.net.*
import io.github.kotlinmania.rustlang.core.net.ipaddr.IpAddr
import io.github.kotlinmania.rustlang.core.ops.range.Bound
import io.github.kotlinmania.rustlang.core.ops.range.RangeBounds
import io.github.kotlinmania.rustlang.core.option.Option
import io.github.kotlinmania.rustlang.core.ptr.mutptr.len
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.rustlang.core.slice.asMutPtr
import io.github.kotlinmania.rustlang.core.slice.len
import io.github.kotlinmania.rustlang.core.str.len
import io.github.kotlinmania.rustlang.core.str.rustChars
import io.github.kotlinmania.serde.de.Error
import io.github.kotlinmania.serdecore.de.Deserialize
import io.github.kotlinmania.serdecore.de.Deserializer
import io.github.kotlinmania.serdecore.de.Visitor
import io.github.kotlinmania.serdecore.ser.Serialize
import io.github.kotlinmania.url.host.Host
import io.github.kotlinmania.url.host.HostInternal
import io.github.kotlinmania.url.host.parseCow
import io.github.kotlinmania.url.host.parseOpaqueCow
import io.github.kotlinmania.url.origin.Origin
import io.github.kotlinmania.url.origin.urlOrigin
import io.github.kotlinmania.url.parser.Context
import io.github.kotlinmania.url.parser.Input
import io.github.kotlinmania.url.parser.ParseError
import io.github.kotlinmania.url.parser.Parser
import io.github.kotlinmania.url.parser.SchemeType
import io.github.kotlinmania.url.parser.SyntaxViolation
import io.github.kotlinmania.url.parser.USERINFO
import io.github.kotlinmania.url.parser.defaultPort
import io.github.kotlinmania.url.parser.toU32
import io.github.kotlinmania.url.pathsegments.PathSegmentsMut
import io.github.kotlinmania.url.pathsegments.new

public typealias Value = Url

public typealias Finished = Url

/**
 * A parsed URL record.
 */
public open class Url(
    /**
     * Syntax in pseudo-BNF:
     *
     *   url = scheme ":" [ hierarchical | non-hierarchical ] [ "?" query ]? [ "#" fragment ]?
     *   non-hierarchical = non-hierarchical-path
     *   non-hierarchical-path = // Does not start with "/"
     *   hierarchical = authority? hierarchical-path
     *   authority = "//" userinfo? host [ ":" port ]?
     *   userinfo = username [ ":" password ]? "@"
     *   hierarchical-path = [ "/" path-segment ]+
     */
    public var serialization: RustAllocString,
    // Components
    public var schemeEnd: UInt,
    // Before ':'
    public var usernameEnd: UInt,
    // Before ':' (if a password is given) or '@' (if not)
    public var hostStart: UInt,
    public var hostEnd: UInt,
    internal var host: HostInternal,
    internal var port: UShort?,
    public var pathStart: UInt,
    // Before initial '/', if any
    public var queryStart: UInt?,
    // Before '?', unlike Position.QueryStart
    public var fragmentStart: UInt?,
) : AsRef<String>, Serialize, Deserialize {
    public open fun clone(): Url = Url(serialization, schemeEnd, usernameEnd, hostStart, hostEnd, host, port, pathStart, queryStart, fragmentStart)

    /**
     * https://url.spec.whatwg.org/#potentially-strip-trailing-spaces-from-an-opaque-path
     */
    public open fun stripTrailingSpacesFromOpaquePath() {
        if (!this.cannotBeABase()) {
            return
        }
        if (this.fragmentStart != null) {
            return
        }
        if (this.queryStart != null) {
            return
        }
        val trailingSpaceCount = this.serialization.chars().rev().takeWhile({ c -> c == ' ' }).count()
        val start = this.serialization.len() - trailingSpaceCount
        this.serialization.truncate(start)
    }

    /**
     * Parse a string as an URL, with this URL as the base URL.
     *
     * The inverse of this is [makeRelative].
     *
     * # Notes
     *
     * - A trailing slash is significant.
     *   Without it, the last path component is considered to be a “file” name
     *   to be removed to get at the “directory” that is used as the base.
     * - A [scheme relative special URL](https://url.spec.whatwg.org/#scheme-relative-special-url-string)
     *   as input replaces everything in the base URL after the scheme.
     * - An absolute URL (with a scheme) as input replaces the whole base URL (even the scheme).
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * // Base without a trailing slash
     * val base = when (val tryResult = Url.parse("https://example.net/a/b.html")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url = when (val tryResult = base.join("c.png")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "https://example.net/a/c.png")
     * // Not /a/b.html/c.png
     * // Base with a trailing slash
     * val base1 = when (val tryResult = Url.parse("https://example.net/a/b/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url1 = when (val tryResult = base1.join("c.png")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.asStr() == "https://example.net/a/b/c.png")
     * // Input as scheme relative special URL
     * val base2 = when (val tryResult = Url.parse("https://alice.com/a")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url2 = when (val tryResult = base2.join("//eve.com/b")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.asStr() == "https://eve.com/b")
     * // Input as base url relative special URL
     * val base3 = when (val tryResult = Url.parse("https://alice.com/a")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url3 = when (val tryResult = base3.join("/v1/meta")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.asStr() == "https://alice.com/v1/meta")
     * // Input as absolute URL
     * val base4 = when (val tryResult = Url.parse("https://alice.com/a")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url4 = when (val tryResult = base4.join("http://eve.com/b")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url4.asStr() == "http://eve.com/b")
     * // http instead of https
     * return Result.Ok(Unit)
     * ```
     *
     * # Errors
     *
     * If the function can not parse an URL from the given string
     * with this URL as the base URL, a [ParseError] variant will be returned.
     *
     * [ParseError]: enum.ParseError.html
     * [makeRelative]: #method.makeRelative
     */
    public open fun join(input: String): Result<Url, ParseError> = Url.options().baseUrl(this).parse(input)

    /**
     * Creates a relative URL if possible, with this URL as the base URL.
     *
     * This is the inverse of [join].
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val base = when (val tryResult = Url.parse("https://example.net/a/b.html")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url = when (val tryResult = Url.parse("https://example.net/a/c.png")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val relative = base.makeRelative(url)
     * check(relative?.let({ s -> s.asStr() }) == "c.png")
     * val base1 = when (val tryResult = Url.parse("https://example.net/a/b/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url1 = when (val tryResult = Url.parse("https://example.net/a/b/c.png")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val relative1 = base1.makeRelative(url1)
     * check(relative1?.let({ s -> s.asStr() }) == "c.png")
     * val base2 = when (val tryResult = Url.parse("https://example.net/a/b/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url2 = when (val tryResult = Url.parse("https://example.net/a/d/c.png")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val relative2 = base2.makeRelative(url2)
     * check(relative2?.let({ s -> s.asStr() }) == "../d/c.png")
     * val base3 = when (val tryResult = Url.parse("https://example.net/a/b.html?c=d")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val url3 = when (val tryResult = Url.parse("https://example.net/a/b.html?e=f")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val relative3 = base3.makeRelative(url3)
     * check(relative3?.let({ s -> s.asStr() }) == "?e=f")
     * return Result.Ok(Unit)
     * ```
     *
     * # Errors
     *
     * If this URL can't be a base for the given URL, `None` is returned.
     * This is for example the case if the scheme, host or port are not the same.
     *
     * [join]: #method.join
     */
    public open fun makeRelative(url: Url): RustAllocString? {
        // Extract the filename of both URIs, these need to be handled separately
        fun extractPathFilename(s: String): Pair<String, String> {
            val lastSlashIdx = s.rfind('/').unwrapOr(0)
            val (path, filename) = run { val s = s; val i = lastSlashIdx; Pair(s.substring(0, i), s.substring(i)) }
            return if (filename.isEmpty()) {
                Pair(path, "")
            } else {
                Pair(path, filename[1 until filename.size])
            }
        }
        if (this.cannotBeABase()) {
            return null
        }
        // Scheme, host and port need to be the same
        if (this.scheme() != url.scheme() || this.host() != url.host() || this.port() != url.port()) {
            return null
        }
        // We ignore username/password at this point
        // The path has to be transformed
        val relative = RustAllocString.new()
        val (basePath, baseFilename) = extractPathFilename(this.path())
        val (urlPath, urlFilename) = extractPathFilename(url.path())
        val basePath1 = basePath.split('/').peekable()
        val urlPath1 = urlPath.split('/').peekable()
        // Skip over the common prefix
        while (basePath1.peek() != null && basePath1.peek() == urlPath1.peek()) {
            basePath1.next()
            urlPath1.next()
        }
        // Add `..` segments for the remainder of the base path
        for (basePathSegment in basePath1) {
            // Skip empty last segments
            if (basePathSegment.isEmpty()) {
                break
            }
            if (!relative.isEmpty()) {
                relative.push('/')
            }
            relative.pushStr("..")
        }
        // Append the remainder of the other URI
        for (urlPathSegment in urlPath1) {
            if (!relative.isEmpty()) {
                relative.push('/')
            }
            relative.pushStr(urlPathSegment)
        }
        // Add the filename if they are not the same
        if (!relative.isEmpty() || baseFilename != urlFilename) {
            // If the URIs filename is empty this means that it was a directory
            // so we'll have to append a '/'.
            //
            // Otherwise append it directly as the new filename.
            if (urlFilename.isEmpty()) {
                relative.push('/')
            } else {
                if (!relative.isEmpty()) {
                    relative.push('/')
                }
                relative.pushStr(urlFilename)
            }
        }
        // Query and fragment are only taken from the other URI
        when (val matchVal = url.query()) {
            null -> {}
            else -> {
                val query = matchVal
                relative.push('?')
                relative.pushStr(query)
            }
        }
        when (val matchVal1 = url.fragment()) {
            null -> {}
            else -> {
                val fragment = matchVal1
                relative.push('#')
                relative.pushStr(fragment)
            }
        }
        return relative
    }

    /**
     * Return the serialization of this URL.
     *
     * This is fast since that serialization is already stored in the `Url` struct.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val urlStr = "https://example.net/"
     * val url = when (val tryResult = Url.parse(urlStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == urlStr)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun asStr(): String = this.serialization.asStr()

    /**
     * Return the serialization of this URL.
     *
     * This consumes the `Url` and takes ownership of the `String` stored in it.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val urlStr = "https://example.net/"
     * val url = when (val tryResult = Url.parse(urlStr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(RustAllocString.from(url) == urlStr)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun intoString(): RustAllocString = fromString(this)

    /**
     * For internal testing, not part of the public API.
     *
     * Methods of the `Url` struct assume a number of invariants.
     * This checks each of these invariants and panic if one is not met.
     * This is for testing rust-url itself.
     */
    public open fun checkInvariants(): Result<Unit, RustAllocString> {
        if (this.schemeEnd.inv() >= 1u) {
            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . scheme_end >= 1" + " ) for URL " + (this.serialization)))
        }
        if (!this.byteAt(0u).isAsciiAlphabetic()) {
            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . byte_at (0) . is_ascii_alphabetic ()" + " ) for URL " + (this.serialization)))
        }
        if (!this.slice(1u until this.schemeEnd).rustChars().all({ c -> when (c) {
            in 'a'..'z', in 'A'..'Z', in '0'..'9', '+', '-', '.' -> true
            else -> false
        } })) {
            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . slice (1 .. self . scheme_end) . chars () . all (| c | matches ! (c , 'a' ..='z' | 'A' ..='Z' | '0' ..='9' | '+' | '-' | '.'))" + " ) for URL " + (this.serialization)))
        }
        run {
            val a = this.byteAt(this.schemeEnd)
            val b = 58u.toUByte()
            if (a != b) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a).toString() + " != " + b + " (" + "self . byte_at (self . scheme_end)" + " != " + "b':'" + ") for URL " + (this.serialization)))
            }
        }
        if (this.slice(this.schemeEnd + 1u until Int.MAX_VALUE).startsWith("//")) {
            // URL with authority
            if (this.usernameEnd != this.serialization.len().toUInt()) {
                when (this.byteAt(this.usernameEnd)) {
                    58u.toUByte() -> {
                        if (this.hostStart.inv() >= this.usernameEnd + 2u) {
                            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . host_start >= self . username_end + 2" + " ) for URL " + (this.serialization)))
                        }
                        run {
                            val a1 = this.byteAt(this.hostStart - 1u)
                            val b1 = 64u.toUByte()
                            if (a1 != b1) {
                                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a1).toString() + " != " + b1 + " (" + "self . byte_at (self . host_start - 1)" + " != " + "b'@'" + ") for URL " + (this.serialization)))
                            }
                        }
                    }
                    64u.toUByte() -> if (this.hostStart.inv() == this.usernameEnd + 1u) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . host_start == self . username_end + 1" + " ) for URL " + (this.serialization)))
                    }
                    else -> {
                        val a2 = this.usernameEnd
                        val b2 = this.schemeEnd + 3u
                        if (a2 != b2) {
                            return Result.Err<Unit, RustAllocString>(RustAllocString.from((a2).toString() + " != " + b2 + " (" + "self . username_end" + " != " + "self . scheme_end + 3" + ") for URL " + (this.serialization)))
                        }
                    }
                }
            }
            if (this.hostStart.inv() >= this.usernameEnd) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . host_start >= self . username_end" + " ) for URL " + (this.serialization)))
            }
            if (this.hostEnd.inv() >= this.hostStart) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . host_end >= self . host_start" + " ) for URL " + (this.serialization)))
            }
            val hostStr = this.slice(this.hostStart until this.hostEnd)
            when (val matchVal = this.host) {
                HostInternal.None -> {
                    val a3 = hostStr
                    val b3 = ""
                    if (a3 != b3) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a3).toString() + " != " + b3 + " (" + "host_str" + " != " + "\"\"" + ") for URL " + (this.serialization)))
                    }
                }
                is HostInternal.Ipv4 -> {
                    val (address) = matchVal
                    val a4 = hostStr
                    val b4 = address.toString()
                    if (a4 != b4) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a4).toString() + " != " + b4 + " (" + "host_str" + " != " + "address . to_string ()" + ") for URL " + (this.serialization)))
                    }
                }
                is HostInternal.Ipv6 -> {
                    val (address1) = matchVal
                    val h: Host<RustAllocString> = Host.Ipv6(address1)
                    run {
                        val a5 = hostStr
                        val b5 = h.toString()
                        if (a5 != b5) {
                            return Result.Err<Unit, RustAllocString>(RustAllocString.from((a5).toString() + " != " + b5 + " (" + "host_str" + " != " + "h . to_string ()" + ") for URL " + (this.serialization)))
                        }
                    }
                }
                HostInternal.Domain -> {
                    if (SchemeType.from(this.scheme()).isSpecial()) {
                        if (!!hostStr.isEmpty()) {
                            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "! host_str . is_empty ()" + " ) for URL " + (this.serialization)))
                        }
                    }
                }
            }
            if (this.pathStart == this.hostEnd) {
                run {
                    val a6 = this.port
                    val b6 = null
                    if (a6 != b6) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a6).toString() + " != " + b6 + " (" + "self . port" + " != " + "None" + ") for URL " + (this.serialization)))
                    }
                }
            } else {
                run {
                    val a7 = this.byteAt(this.hostEnd)
                    val b7 = 58u.toUByte()
                    if (a7 != b7) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a7).toString() + " != " + b7 + " (" + "self . byte_at (self . host_end)" + " != " + "b':'" + ") for URL " + (this.serialization)))
                    }
                }
                val portStr = this.slice(this.hostEnd + 1u until this.pathStart)
                run {
                    val a8 = this.port
                    val b8 = (portStr.toUShortOrNull()?.let { Result.Ok<UShort, String>(it) } ?: Result.Err<UShort, String>("failed to parse UShort")).expect("Couldn't parse port?")
                    if (a8 != b8) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a8).toString() + " != " + b8 + " (" + "self . port" + " != " + "Some (port_str . parse ::< u16 > () . expect (\"Couldn't parse port?\"))" + ") for URL " + (this.serialization)))
                    }
                }
            }
            if ((if (this.pathStart.inv()) 1 else 0) == this.serialization.len() ||
                when (this.byteAt(this.pathStart)) {
                    47u.toUByte(), 35u.toUByte(), 63u.toUByte() -> true
                    else -> false
                }) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . path_start as usize == self . serialization . len () || matches ! (self . byte_at (self . path_start) , b'/' | b'#' | b'?')" + " ) for URL " + (this.serialization)))
            }
        } else {
            run {
                val a9 = this.usernameEnd
                val b9 = this.schemeEnd + 1u
                if (a9 != b9) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from((a9).toString() + " != " + b9 + " (" + "self . username_end" + " != " + "self . scheme_end + 1" + ") for URL " + (this.serialization)))
                }
            }
            run {
                val a10 = this.hostStart
                val b10 = this.schemeEnd + 1u
                if (a10 != b10) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from((a10).toString() + " != " + b10 + " (" + "self . host_start" + " != " + "self . scheme_end + 1" + ") for URL " + (this.serialization)))
                }
            }
            run {
                val a11 = this.hostEnd
                val b11 = this.schemeEnd + 1u
                if (a11 != b11) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from((a11).toString() + " != " + b11 + " (" + "self . host_end" + " != " + "self . scheme_end + 1" + ") for URL " + (this.serialization)))
                }
            }
            run {
                val a12 = this.host
                val b12 = HostInternal.None
                if (a12 != b12) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from((a12).toString() + " != " + b12 + " (" + "self . host" + " != " + "HostInternal :: None" + ") for URL " + (this.serialization)))
                }
            }
            run {
                val a13 = this.port
                val b13 = null
                if (a13 != b13) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from((a13).toString() + " != " + b13 + " (" + "self . port" + " != " + "None" + ") for URL " + (this.serialization)))
                }
            }
            if (this.path().startsWith("//")) {
                run {
                    val a14 = this.byteAt(this.schemeEnd + 1u)
                    val b14 = 47u.toUByte()
                    if (a14 != b14) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a14).toString() + " != " + b14 + " (" + "self . byte_at (self . scheme_end + 1)" + " != " + "b'/'" + ") for URL " + (this.serialization)))
                    }
                }
                run {
                    val a15 = this.byteAt(this.schemeEnd + 2u)
                    val b15 = 46u.toUByte()
                    if (a15 != b15) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a15).toString() + " != " + b15 + " (" + "self . byte_at (self . scheme_end + 2)" + " != " + "b'.'" + ") for URL " + (this.serialization)))
                    }
                }
                run {
                    val a16 = this.pathStart
                    val b16 = this.schemeEnd + 3u
                    if (a16 != b16) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a16).toString() + " != " + b16 + " (" + "self . path_start" + " != " + "self . scheme_end + 3" + ") for URL " + (this.serialization)))
                    }
                }
            } else {
                run {
                    val a17 = this.pathStart
                    val b17 = this.schemeEnd + 1u
                    if (a17 != b17) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a17).toString() + " != " + b17 + " (" + "self . path_start" + " != " + "self . scheme_end + 1" + ") for URL " + (this.serialization)))
                    }
                }
            }
        }
        when (val matchVal1 = this.queryStart) {
            null -> {}
            else -> {
                val start = matchVal1
                if (start.inv() >= this.pathStart) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "start >= self . path_start" + " ) for URL " + (this.serialization)))
                }
                run {
                    val a18 = this.byteAt(start)
                    val b18 = 63u.toUByte()
                    if (a18 != b18) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a18).toString() + " != " + b18 + " (" + "self . byte_at (start)" + " != " + "b'?'" + ") for URL " + (this.serialization)))
                    }
                }
            }
        }
        when (val matchVal2 = this.fragmentStart) {
            null -> {}
            else -> {
                val start1 = matchVal2
                if (start1.inv() >= this.pathStart) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "start >= self . path_start" + " ) for URL " + (this.serialization)))
                }
                run {
                    val a19 = this.byteAt(start1)
                    val b19 = 35u.toUByte()
                    if (a19 != b19) {
                        return Result.Err<Unit, RustAllocString>(RustAllocString.from((a19).toString() + " != " + b19 + " (" + "self . byte_at (start)" + " != " + "b'#'" + ") for URL " + (this.serialization)))
                    }
                }
            }
        }
        run {
            val matchVal3 = Pair(this.queryStart, this.fragmentStart)
            if (matchVal3.first != null && matchVal3.second != null) {
                val queryStart = matchVal3.first!!
                val fragmentStart = matchVal3.second!!
                if (fragmentStart.inv() > queryStart) {
                    return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "fragment_start > query_start" + " ) for URL " + (this.serialization)))
                }
            } else {}
        }
        val other = Url.parse(this.asStr()).expect("Failed to parse myself?")
        run {
            val a20 = this.serialization
            val b20 = other.serialization
            if (a20 != b20) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a20).toString() + " != " + b20 + " (" + "& self . serialization" + " != " + "& other . serialization" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a21 = this.schemeEnd
            val b21 = other.schemeEnd
            if (a21 != b21) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a21).toString() + " != " + b21 + " (" + "self . scheme_end" + " != " + "other . scheme_end" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a22 = this.usernameEnd
            val b22 = other.usernameEnd
            if (a22 != b22) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a22).toString() + " != " + b22 + " (" + "self . username_end" + " != " + "other . username_end" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a23 = this.hostStart
            val b23 = other.hostStart
            if (a23 != b23) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a23).toString() + " != " + b23 + " (" + "self . host_start" + " != " + "other . host_start" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a24 = this.hostEnd
            val b24 = other.hostEnd
            if (a24 != b24) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a24).toString() + " != " + b24 + " (" + "self . host_end" + " != " + "other . host_end" + ") for URL " + (this.serialization)))
            }
        }
        if (!this.host == other.host || Pair(this.hostStr(), other.hostStr()) == Pair(null, "")) {
            return Result.Err<Unit, RustAllocString>(RustAllocString.from("!( " + "self . host == other . host || (self . host_str () , other . host_str ()) == (None , Some (\"\"))" + " ) for URL " + (this.serialization)))
        }
        run {
            val a25 = this.port
            val b25 = other.port
            if (a25 != b25) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a25).toString() + " != " + b25 + " (" + "self . port" + " != " + "other . port" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a26 = this.pathStart
            val b26 = other.pathStart
            if (a26 != b26) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a26).toString() + " != " + b26 + " (" + "self . path_start" + " != " + "other . path_start" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a27 = this.queryStart
            val b27 = other.queryStart
            if (a27 != b27) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a27).toString() + " != " + b27 + " (" + "self . query_start" + " != " + "other . query_start" + ") for URL " + (this.serialization)))
            }
        }
        run {
            val a28 = this.fragmentStart
            val b28 = other.fragmentStart
            if (a28 != b28) {
                return Result.Err<Unit, RustAllocString>(RustAllocString.from((a28).toString() + " != " + b28 + " (" + "self . fragment_start" + " != " + "other . fragment_start" + ") for URL " + (this.serialization)))
            }
        }
        return Result.Ok<Unit, RustAllocString>(Unit)
    }

    /**
     * Return the origin of this URL (<https://url.spec.whatwg.org/#origin>)
     *
     * Note: this returns an opaque origin for `file:` URLs, which causes
     * `url.origin() != url.origin()`.
     *
     * # Examples
     *
     * URL with `ftp` scheme:
     *
     * ```kotlin
     * import host.Host
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import origin.Origin
     *
     * val url = when (val tryResult = Url.parse("ftp://example.com/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.origin() == Origin.Tuple("ftp", Host.Domain("example.com"), 21))
     * return Result.Ok(Unit)
     * ```
     *
     * URL with `blob` scheme:
     *
     * ```kotlin
     * import host.Host
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import origin.Origin
     *
     * val url = when (val tryResult = Url.parse("blob:https://example.com/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.origin() == Origin.Tuple("https", Host.Domain("example.com"), 443))
     * return Result.Ok(Unit)
     * ```
     *
     * URL with `file` scheme:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("file:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url.origin().isTuple())
     * val otherUrl = when (val tryResult = Url.parse("file:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.origin() != otherUrl.origin())
     * return Result.Ok(Unit)
     * ```
     *
     * URL with other scheme:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("foo:bar")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url.origin().isTuple())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun origin(): Origin = urlOrigin(this)

    /**
     * Return the scheme of this URL, lower-cased, as an ASCII string without the ':' delimiter.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("file:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.scheme() == "file")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun scheme(): String = this.slice(0u until this.schemeEnd)

    /**
     * Return whether the URL is special (has a special scheme)
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * check(when (val tryResult = Url.parse("http:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.isSpecial())
     * check(when (val tryResult = Url.parse("file:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.isSpecial())
     * check(!when (val tryResult = Url.parse("moz:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.isSpecial())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun isSpecial(): Boolean {
        val schemeType = SchemeType.from(this.scheme())
        return schemeType.isSpecial()
    }

    /**
     * Return whether the URL has an `authority`,
     * which can contain a username, password, host, and port number.
     *
     * URLs that do *not* are either path-only like `unix: / run / foo.socket`
     * or cannot-be-a-base like `data: text / plain, Stuff`.
     *
     * See also the `authority` method.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.hasAuthority())
     * val url1 = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url1.hasAuthority())
     * val url2 = when (val tryResult = Url.parse("data:text/plain,Stuff")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url2.hasAuthority())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun hasAuthority(): Boolean {
        check(this.byteAt(this.schemeEnd) == 58u.toUByte())
        return this.slice(this.schemeEnd until Int.MAX_VALUE).startsWith("://")
    }

    /**
     * Return the authority of this URL as an ASCII string.
     *
     * Non-ASCII domains are punycode-encoded per IDNA if this is the host
     * of a special URL, or percent encoded for non-special URLs.
     * IPv6 addresses are given between `[` and `]` brackets.
     * Ports are omitted if they match the well known port of a special URL.
     *
     * Username and password are percent-encoded.
     *
     * See also the `hasAuthority` method.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.authority() == "")
     * val url1 = when (val tryResult = Url.parse("file:///tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.authority() == "")
     * val url2 = when (val tryResult = Url.parse("https://user:password@example.com/tmp/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.authority() == "user:password@example.com")
     * val url3 = when (val tryResult = Url.parse("irc://àlex.рф.example.com:6667/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.authority() == "%C3%A0lex.%D1%80%D1%84.example.com:6667")
     * val url4 = when (val tryResult = Url.parse("http://àlex.рф.example.com:80/foo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url4.authority() == "xn--lex-8ka.xn--p1ai.example.com")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun authority(): String {
        val schemeSeparatorLen = ("://").length.toUInt()
        return if (this.hasAuthority() && this.pathStart > this.schemeEnd + schemeSeparatorLen) {
            this.slice(this.schemeEnd + schemeSeparatorLen until this.pathStart)
        } else {
            ""
        }
    }

    /**
     * Return whether this URL is a cannot-be-a-base URL,
     * meaning that parsing a relative URL string with this URL as the base will return an error.
     *
     * This is the case if the scheme and `:` delimiter are not followed by a `/` slash,
     * as is typically the case of `data:` and `mailto:` URLs.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url.cannotBeABase())
     * val url1 = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url1.cannotBeABase())
     * val url2 = when (val tryResult = Url.parse("data:text/plain,Stuff")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.cannotBeABase())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun cannotBeABase(): Boolean = !this.slice(this.schemeEnd + 1u until Int.MAX_VALUE).startsWith('/')

    /**
     * Return the username for this URL (typically the empty string)
     * as a percent-encoded ASCII string.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.username() == "rms")
     * val url1 = when (val tryResult = Url.parse("ftp://:secret123@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.username() == "")
     * val url2 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.username() == "")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun username(): String {
        val schemeSeparatorLen = ("://").length.toUInt()
        return if (this.hasAuthority() && this.usernameEnd > this.schemeEnd + schemeSeparatorLen) {
            this.slice(this.schemeEnd + schemeSeparatorLen until this.usernameEnd)
        } else {
            ""
        }
    }

    /**
     * Return the password for this URL, if any, as a percent-encoded ASCII string.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("ftp://rms:secret123@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.password() == "secret123")
     * val url1 = when (val tryResult = Url.parse("ftp://:secret123@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.password() == "secret123")
     * val url2 = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.password() == null)
     * val url3 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.password() == null)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun password(): String? {
        // This ':' is not the one marking a port number since a host can not be empty.
        // (Except for file: URLs, which do not have port numbers.)
        return if (this.hasAuthority() && this.usernameEnd != this.serialization.len().toUInt() && this.byteAt(this.usernameEnd) == 58u.toUByte()) {
            check(this.byteAt(this.hostStart - 1u) == 64u.toUByte())
            this.slice(this.usernameEnd + 1u until this.hostStart - 1u)
        } else {
            null
        }
    }

    /**
     * Equivalent to `url.host().isSome()`.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.hasHost())
     * val url1 = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url1.hasHost())
     * val url2 = when (val tryResult = Url.parse("data:text/plain,Stuff")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(!url2.hasHost())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun hasHost(): Boolean =
        !when (this.host) {
            HostInternal.None -> true
            else -> false
        }

    /**
     * Return the string representation of the host (domain or IP address) for this URL, if any.
     *
     * Non-ASCII domains are punycode-encoded per IDNA if this is the host
     * of a special URL, or percent encoded for non-special URLs.
     * IPv6 addresses are given between `[` and `]` brackets.
     *
     * Cannot-be-a-base URLs (typical of `data:` and `mailto:`) and some `file:` URLs
     * don’t have a host.
     *
     * See also the `host` method.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://127.0.0.1/index.html")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.hostStr() == "127.0.0.1")
     * val url1 = when (val tryResult = Url.parse("https://subdomain.example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.hostStr() == "subdomain.example.com")
     * val url2 = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.hostStr() == "example.com")
     * val url3 = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.hostStr() == null)
     * val url4 = when (val tryResult = Url.parse("data:text/plain,Stuff")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url4.hostStr() == null)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun hostStr(): String? =
        if (this.hasHost()) {
            this.slice(this.hostStart until this.hostEnd)
        } else {
            null
        }

    /**
     * Return the parsed representation of the host for this URL.
     * Non-ASCII domain labels are punycode-encoded per IDNA if this is the host
     * of a special URL, or percent encoded for non-special URLs.
     *
     * Cannot-be-a-base URLs (typical of `data:` and `mailto:`) and some `file:` URLs
     * don’t have a host.
     *
     * See also the `hostStr` method.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://127.0.0.1/index.html")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.host() != null)
     * val url1 = when (val tryResult = Url.parse("ftp://rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.host() != null)
     * val url2 = when (val tryResult = Url.parse("unix:/run/foo.socket")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.host() == null)
     * val url3 = when (val tryResult = Url.parse("data:text/plain,Stuff")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.host() == null)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun host(): Host<String>? =
        when (val matchVal = this.host) {
            HostInternal.None -> null
            HostInternal.Domain -> Host.Domain(this.slice(this.hostStart until this.hostEnd))
            is HostInternal.Ipv4 -> {
                val (address) = matchVal
                Host.Ipv4(address)
            }
            is HostInternal.Ipv6 -> {
                val (address1) = matchVal
                Host.Ipv6(address1)
            }
        }

    /**
     * If this URL has a host and it is a domain name (not an IP address), return it.
     * Non-ASCII domains are punycode-encoded per IDNA if this is the host
     * of a special URL, or percent encoded for non-special URLs.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://127.0.0.1/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.domain() == null)
     * val url1 = when (val tryResult = Url.parse("mailto:rms@example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.domain() == null)
     * val url2 = when (val tryResult = Url.parse("https://example.com/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.domain() == "example.com")
     * val url3 = when (val tryResult = Url.parse("https://subdomain.example.com/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url3.domain() == "subdomain.example.com")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun domain(): String? =
        when (this.host) {
            HostInternal.Domain -> this.slice(this.hostStart until this.hostEnd)
            else -> null
        }

    /**
     * Return the port number for this URL, if any.
     *
     * Note that default port numbers are never reflected by the serialization,
     * use the `portOrKnownDefault()` method if you want a default port number returned.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.port() == null)
     * val url1 = when (val tryResult = Url.parse("https://example.com:443/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.port() == null)
     * val url2 = when (val tryResult = Url.parse("ssh://example.com:22")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.port() == 22u.toUShort())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun port(): UShort? = this.port

    /**
     * Return the port number for this URL, or the default port number if it is known.
     *
     * This method only knows the default port number
     * of the `http`, `https`, `ws`, `wss` and `ftp` schemes.
     *
     * For URLs in these schemes, this method always returns `Some(_)`.
     * For other schemes, it is the same as `Url.port()`.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("foo://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.portOrKnownDefault() == null)
     * val url1 = when (val tryResult = Url.parse("foo://example.com:1456")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.portOrKnownDefault() == 1456u.toUShort())
     * val url2 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.portOrKnownDefault() == 443u.toUShort())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun portOrKnownDefault(): UShort? = (this.port ?: defaultPort(this.scheme()))

    /**
     * Return the path for this URL, as a percent-encoded ASCII string.
     * For cannot-be-a-base URLs, this is an arbitrary string that doesn’t start with '/'.
     * For other URLs, this starts with a '/' slash
     * and continues with slash-separated path segments.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://example.com/api/versions?page=2")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.path() == "/api/versions")
     * val url1 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.path() == "/")
     * val url2 = when (val tryResult = Url.parse("https://example.com/countries/việt nam")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.path() == "/countries/vi%E1%BB%87t%20nam")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun path(): String =
        run {
            val matchVal = Pair(this.queryStart, this.fragmentStart)
            when {
                matchVal.first == null && matchVal.second == null -> this.slice(this.pathStart until Int.MAX_VALUE)
                matchVal.first != null -> {
                    val nextComponentStart = matchVal.first!!
                    this.slice(this.pathStart until nextComponentStart)
                }
                else -> {
                    val nextComponentStart1 = matchVal.second!!
                    this.slice(this.pathStart until nextComponentStart1)
                }
            }
        }

    /**
     * Unless this URL is cannot-be-a-base,
     * return an iterator of '/' slash-separated path segments,
     * each as a percent-encoded ASCII string.
     *
     * Return `None` for cannot-be-a-base URLs.
     *
     * When `Some` is returned, the iterator always contains at least one string
     * (which may be empty).
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://example.com/foo/bar")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * var pathSegments = when (val tryResult = (url.pathSegments()?.let { Result.Ok<Split<Char>, String>(it) } ?: Result.Err<Split<Char>, String>("cannot be base"))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(pathSegments.next() == "foo")
     * check(pathSegments.next() == "bar")
     * check(pathSegments.next() == null)
     * val url1 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * var pathSegments1 = when (val tryResult = (url1.pathSegments()?.let { Result.Ok<Split<Char>, String>(it) } ?: Result.Err<Split<Char>, String>("cannot be base"))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(pathSegments1.next() == "")
     * check(pathSegments1.next() == null)
     * val url2 = when (val tryResult = Url.parse("data:text/plain,HelloWorld")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url2.pathSegments() == null)
     * val url3 = when (val tryResult = Url.parse("https://example.com/countries/việt nam")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * var pathSegments2 = when (val tryResult = (url3.pathSegments()?.let { Result.Ok<Split<Char>, String>(it) } ?: Result.Err<Split<Char>, String>("cannot be base"))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(pathSegments2.next() == "countries")
     * check(pathSegments2.next() == "vi%E1%BB%87t%20nam")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun pathSegments(): Split<Char>? {
        val path = this.path()
        return (path.takeIf { it.startsWith('/') }?.substring(1))?.let({ remainder -> remainder.split('/') })
    }

    /**
     * Return this URL’s query string, if any, as a percent-encoded ASCII string.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import parser.ParseError
     *
     * fun run(): Result<Unit, ParseError> {
     *     val url = when (val tryResult = Url.parse("https://example.com/products?page=2")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }
     *     val query = url.query()
     *     check(query == "page=2")
     *     val url1 = when (val tryResult = Url.parse("https://example.com/products")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }
     *     val query1 = url1.query()
     *     check(query1 == null)
     *     val url2 = when (val tryResult = Url.parse("https://example.com/?country=español")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }
     *     val query2 = url2.query()
     *     check(query2 == "country=espa%C3%B1ol")
     *     return Result.Ok<Unit, ParseError>(Unit)
     * }
     * run().unwrap()
     * return Result.Ok(Unit)
     * ```
     */
    public open fun query(): String? =
        run {
            val matchVal = Pair(this.queryStart, this.fragmentStart)
            when {
                matchVal.first == null -> null
                matchVal.first != null && matchVal.second == null -> {
                    val queryStart = matchVal.first!!
                    check(this.byteAt(queryStart) == 63u.toUByte())
                    this.slice(queryStart + 1u until Int.MAX_VALUE)
                }
                else -> {
                    val queryStart1 = matchVal.first!!
                    val fragmentStart = matchVal.second!!
                    check(this.byteAt(queryStart1) == 63u.toUByte())
                    this.slice(queryStart1 + 1u until fragmentStart)
                }
            }
        }

    /**
     * Parse the URL’s query string, if any, as `application / x - www - form - urlencoded`
     * and return an iterator of (key, value) pairs.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://example.com/products?page=2&sort=desc")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * var pairs = url.queryPairs()
     * check(pairs.count() == 2)
     * check(pairs.next() == Pair("page", "2"))
     * check(pairs.next() == Pair("sort", "desc"))
     * return Result.Ok(Unit)
     * ```
     */
    public open fun queryPairs(): Parse = parse((this.query() ?: "").encodeToByteArray().map { it.toUByte() })

    /**
     * Return this URL’s fragment identifier, if any.
     *
     * A fragment is the part of the URL after the `#` symbol.
     * The fragment is optional and, if present, contains a fragment identifier
     * that identifies a secondary resource, such as a section heading
     * of a document.
     *
     * In HTML, the fragment identifier is usually the id attribute of a an element
     * that is scrolled to on load. Browsers typically will not send the fragment portion
     * of a URL to the server.
     *
     * **Note:** the parser did *not* percent-encode this component,
     * but the input may have been percent-encoded already.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * val url = when (val tryResult = Url.parse("https://example.com/data.csv#row=4")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.fragment() == "row=4")
     * val url1 = when (val tryResult = Url.parse("https://example.com/data.csv#cell=4,1-6,2")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url1.fragment() == "cell=4,1-6,2")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun fragment(): String? =
        this.fragmentStart?.let({ start ->
            check(this.byteAt(start) == 35u.toUByte())
            this.slice(start + 1u until Int.MAX_VALUE)
        })

    public open fun <R> mutate(f: (Parser) -> R): R {
        val parser = Parser.forSetter((this.serialization).also { this.serialization = RustAllocString.default() })
        val result = f(parser)
        this.serialization = parser.serialization
        return result
    }

    /**
     * Change this URL’s fragment identifier.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.com/data.csv")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "https://example.com/data.csv")
     * url.setFragment("cell=4,1-6,2")
     * check(url.asStr() == "https://example.com/data.csv#cell=4,1-6,2")
     * check(url.fragment() == "cell=4,1-6,2")
     * url.setFragment(null)
     * check(url.asStr() == "https://example.com/data.csv")
     * check(url.fragment() == null)
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setFragment(fragment: String?) {
        // Remove any previous fragment
        when (val matchVal = this.fragmentStart) {
            null -> {}
            else -> {
                val start = matchVal
                check(this.byteAt(start) == 35u.toUByte())
                this.serialization.truncate(start.toInt())
            }
        }
        // Write the new one
        if (fragment != null) {
            val input = fragment
            this.fragmentStart = toU32(this.serialization.len()).unwrap()
            this.serialization.push('#')
            this.mutate({ parser -> parser.parseFragment(Input.newNoTrim(input)) })
        } else {
            this.fragmentStart = null
            this.stripTrailingSpacesFromOpaquePath()
        }
    }

    public open fun takeFragment(): RustAllocString? =
        (this.fragmentStart.also { this.fragmentStart = null })?.let({ start ->
            check(this.byteAt(start) == 35u.toUByte())
            val fragment = RustAllocString.from(this.slice(start + 1 until Int.MAX_VALUE))
            this.serialization.truncate(start.toInt())
            fragment
        })

    public open fun restoreAlreadyParsedFragment(fragment: RustAllocString?) {
        if (fragment != null) {
            val fragment1 = fragment
            check(this.fragmentStart == null)
            this.fragmentStart = toU32(this.serialization.len()).unwrap()
            this.serialization.push('#')
            this.serialization.pushStr(fragment1.asStr())
        }
    }

    /**
     * Change this URL’s query string. If `query` is `None`, this URL's
     * query string will be cleared.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.com/products")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "https://example.com/products")
     * url.setQuery("page=2")
     * check(url.asStr() == "https://example.com/products?page=2")
     * check(url.query() == "page=2")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setQuery(query: String?) {
        val fragment = this.takeFragment()
        // Remove any previous query
        when (val matchVal = this.queryStart.also { this.queryStart = null }) {
            null -> {}
            else -> {
                val start = matchVal
                check(this.byteAt(start) == 63u.toUByte())
                this.serialization.truncate(start.toInt())
            }
        }
        // Write the new query, if any
        if (query != null) {
            val input = query
            this.queryStart = toU32(this.serialization.len()).unwrap()
            this.serialization.push('?')
            val schemeType = SchemeType.from(this.scheme())
            val schemeEnd = this.schemeEnd
            this.mutate({ parser ->
                val vfn = parser.violationFn
                parser.parseQuery(schemeType, schemeEnd, Input.newTrimTabAndNewlines(input, vfn))
            })
        } else {
            this.queryStart = null
            if (fragment == null) {
                this.stripTrailingSpacesFromOpaquePath()
            }
        }
        this.restoreAlreadyParsedFragment(fragment)
    }

    /**
     * Manipulate this URL’s query string, viewed as a sequence of name/value pairs
     * in `application / x - www - form - urlencoded` syntax.
     *
     * The return value has a method-chaining API:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.net?lang=fr#nav")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.query() == "lang=fr")
     * url.queryPairsMut().appendPair("foo", "bar")
     * check(url.query() == "lang=fr&foo=bar")
     * check(url.asStr() == "https://example.net/?lang=fr&foo=bar#nav")
     * url.queryPairsMut().clear().appendPair("foo", "bar & baz").appendPair("saisons", "Été+hiver")
     * check(url.query() == "foo=bar+%26+baz&saisons=%C3%89t%C3%A9%2Bhiver")
     * check(url.asStr() == "https://example.net/?foo=bar+%26+baz&saisons=%C3%89t%C3%A9%2Bhiver#nav")
     * return Result.Ok(Unit)
     * ```
     *
     * Note: `url.queryPairsMut().clear();` is equivalent to `url.setQuery(Some(""))`,
     * not `url.setQuery(None)`.
     *
     * The state of `Url` is unspecified if this return value is leaked without being dropped.
     */
    public open fun queryPairsMut(): Serializer<UrlQuery> {
        val fragment = this.takeFragment()
        val queryStart: Int
        when (val matchVal = this.queryStart) {
            null -> {
                queryStart = this.serialization.len()
                this.queryStart = toU32(queryStart).unwrap()
                this.serialization.push('?')
            }
            else -> {
                val start = matchVal
                check(this.byteAt(start) == 63u.toUByte())
                queryStart = start.toInt()
            }
        }
        val query = UrlQuery(url = this, fragment = fragment)
        return Serializer.forSuffix(query, queryStart + ("?").length)
    }

    public open fun takeAfterPath(): RustAllocString =
        run {
            val matchVal = Pair(this.queryStart, this.fragmentStart)
            when {
                matchVal.first != null -> {
                    val i = matchVal.first!!
                    val afterPath = RustAllocString.from(this.slice(i until Int.MAX_VALUE))
                    this.serialization.truncate(i.toInt())
                    afterPath
                }
                matchVal.first == null && matchVal.second != null -> {
                    val i1 = matchVal.second!!
                    val afterPath1 = RustAllocString.from(this.slice(i1 until Int.MAX_VALUE))
                    this.serialization.truncate(i1.toInt())
                    afterPath1
                }
                else -> RustAllocString.new()
            }
        }

    /**
     * Change this URL’s path.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * url.setPath("api/comments")
     * check(url.asStr() == "https://example.com/api/comments")
     * check(url.path() == "/api/comments")
     * var url1 = when (val tryResult = Url.parse("https://example.com/api")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * url1.setPath("data/report.csv")
     * check(url1.asStr() == "https://example.com/data/report.csv")
     * check(url1.path() == "/data/report.csv")
     * // `setPath` percent-encodes the given string if it's not already percent-encoded.
     * var url2 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * url2.setPath("api/some comments")
     * check(url2.asStr() == "https://example.com/api/some%20comments")
     * check(url2.path() == "/api/some%20comments")
     * // `setPath` will not double percent-encode the string if it's already percent-encoded.
     * var url3 = when (val tryResult = Url.parse("https://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * url3.setPath("api/some%20comments")
     * check(url3.asStr() == "https://example.com/api/some%20comments")
     * check(url3.path() == "/api/some%20comments")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setPath(path: String) {
        var path1 = path
        val afterPath = this.takeAfterPath()
        val oldAfterPathPos = toU32(this.serialization.len()).unwrap()
        val cannotBeABase = this.cannotBeABase()
        val schemeType = SchemeType.from(this.scheme())
        this.serialization.truncate(this.pathStart.toInt())
        this.mutate({ parser ->
            if (cannotBeABase) {
                if (path1.startsWith('/')) {
                    parser.serialization.pushStr("%2F")
                    path1 = path1.substring(1)
                }
                parser.parseCannotBeABasePath(Input.newNoTrim(path1))
            } else {
                val localStorageL1781C16 = AddressableLocal(true, PrimitiveLayouts.BOOL)
                // Note
                parser.parsePathStart(schemeType, RustMutableReference(localStorageL1781C16.asMutPtr(), localStorageL1781C16.layout), Input.newNoTrim(path1))
            }
        })
        this.restoreAfterPath(oldAfterPathPos, afterPath.asStr())
    }

    /**
     * Return an object with methods to manipulate this URL’s path segments.
     *
     * Return `Err(())` if this URL is cannot-be-a-base.
     */
    public open fun pathSegmentsMut(): Result<PathSegmentsMut, Unit> =
        if (this.cannotBeABase()) {
            Result.Err<PathSegmentsMut, Unit>(Unit)
        } else {
            Result.Ok<PathSegmentsMut, Unit>(new(this))
        }

    public open fun restoreAfterPath(oldAfterPathPosition: UInt, afterPath: String) {
        val newAfterPathPosition = toU32(this.serialization.len()).unwrap()
        val adjust =
            { index: RustMutableReference<UInt> ->
                index -= oldAfterPathPosition
                index += newAfterPathPosition
            }
        when (val matchVal = this.queryStart) {
            null -> {}
            else -> {
                val index = matchVal
                adjust(index)
            }
        }
        when (val matchVal1 = this.fragmentStart) {
            null -> {}
            else -> {
                val index1 = matchVal1
                adjust(index1)
            }
        }
        this.serialization.pushStr(afterPath)
    }

    /**
     * Change this URL’s port number.
     *
     * Note that default port numbers are not reflected in the serialization.
     *
     * If this URL is cannot-be-a-base, does not have a host, or has the `file` scheme;
     * do nothing and return `Err`.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("ssh://example.net:2048/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url.setPort(4096).mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "ssh://example.net:4096/")
     * when (val tryResult = url.setPort(null).mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "ssh://example.net/")
     * return Result.Ok(Unit)
     * ```
     *
     * Known default port numbers are not reflected:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.org/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url.setPort(443).mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.port() == null)
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot set port for cannot-be-a-base URLs:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rms@example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setPort(80)
     * check(result.isErr())
     * val result1 = url.setPort(null)
     * check(result1.isErr())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setPort(port: UShort?): Result<Unit, Unit> {
        var port1 = port
        // hasHost implies !cannotBeABase
        if (!this.hasHost() || this.host() == Host.Domain("") || this.scheme() == "file") {
            return Result.Err<Unit, Unit>(Unit)
        }
        if (port1 != null && port1 == defaultPort(this.scheme())) {
            port1 = null
        }
        this.setPortInternal(port1)
        return Result.Ok<Unit, Unit>(Unit)
    }

    public open fun setPortInternal(port: UShort?) {
        run {
            val matchVal = Pair(this.port, port)
            when {
                matchVal.first == null && matchVal.second == null -> {}
                matchVal.first != null && matchVal.second == null -> {
                    this.serialization.drain(run { val rStart: Int = this.hostEnd.toInt(); val rEnd: Int = this.pathStart.toInt(); object : RangeBounds<Int> { override fun startBound(): Bound<Int> = Bound.Included(rStart); override fun endBound(): Bound<Int> = Bound.Excluded(rEnd) } })
                    val offset = this.pathStart - this.hostEnd
                    this.pathStart = this.hostEnd
                    when (val matchVal1 = this.queryStart) {
                        null -> {}
                        else -> {
                            var index = matchVal1
                            index -= offset
                        }
                    }
                    when (val matchVal2 = this.fragmentStart) {
                        null -> {}
                        else -> {
                            var index1 = matchVal2
                            index1 -= offset
                        }
                    }
                }
                matchVal.first != null && matchVal.second != null && matchVal.first == matchVal.second -> {}
                else -> {
                    val new = matchVal.second!!
                    val pathAndAfter = RustAllocString.from(this.slice(this.pathStart until Int.MAX_VALUE))
                    this.serialization.truncate(this.hostEnd.toInt())
                    this.serialization.pushStr(":$new")
                    val oldPathStart = this.pathStart
                    val newPathStart = toU32(this.serialization.len()).unwrap()
                    this.pathStart = newPathStart
                    val adjust =
                        { index2: RustMutableReference<UInt> ->
                            index2 -= oldPathStart
                            index2 += newPathStart
                        }
                    when (val matchVal3 = this.queryStart) {
                        null -> {}
                        else -> {
                            val index2 = matchVal3
                            adjust(index2)
                        }
                    }
                    when (val matchVal4 = this.fragmentStart) {
                        null -> {}
                        else -> {
                            val index3 = matchVal4
                            adjust(index3)
                        }
                    }
                    this.serialization.pushStr(pathAndAfter.asStr())
                }
            }
        }
        this.port = port
    }

    /**
     * Change this URL’s host.
     *
     * Removing the host (calling this with `None`)
     * will also remove any username, password, and port number.
     *
     * # Examples
     *
     * Change host:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setHost("rust-lang.org")
     * check(result.isOk())
     * check(url.asStr() == "https://rust-lang.org/")
     * return Result.Ok(Unit)
     * ```
     *
     * Remove host:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("foo://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setHost(null)
     * check(result.isOk())
     * check(url.asStr() == "foo:/")
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot remove host for `special` schemes (e.g. `http`):
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setHost(null)
     * check(result.isErr())
     * check(url.asStr() == "https://example.net/")
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot change or remove host for cannot-be-a-base URLs:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rms@example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setHost("rust-lang.org")
     * check(result.isErr())
     * check(url.asStr() == "mailto:rms@example.net")
     * val result1 = url.setHost(null)
     * check(result1.isErr())
     * check(url.asStr() == "mailto:rms@example.net")
     * return Result.Ok(Unit)
     * ```
     *
     * # Errors
     *
     * If this URL is cannot-be-a-base or there is an error parsing the given `host`,
     * a [ParseError] variant will be returned.
     *
     * [ParseError]: enum.ParseError.html
     */
    public open fun setHost(host: String?): Result<Unit, ParseError> {
        if (this.cannotBeABase()) {
            return Result.Err<Unit, ParseError>(ParseError.SetHostOnCannotBeABaseUrl)
        }
        val schemeType = SchemeType.from(this.scheme())
        if (host != null) {
            val host1 = host
            if (host1.isEmpty() && schemeType.isSpecial() && !schemeType.isFile()) {
                return Result.Err<Unit, ParseError>(ParseError.EmptyHost)
            }
            var hostSubstr = host1
            // Otherwise, if c is U+003A (:) and the [] flag is unset, then
            if (!host1.startsWith('[') || !host1.endsWith(']')) {
                run {
                    val matchVal = host1.indexOf(':').takeIf { it >= 0 }
                    when {
                        matchVal != null && matchVal == 0 -> {
                            // If buffer is the empty string, validation error, return failure.
                            return Result.Err<Unit, ParseError>(ParseError.InvalidDomainCharacter)
                        }
                        // Let host be the result of host parsing buffer
                        matchVal != null -> {
                            val colonIndex = matchVal
                            hostSubstr = host1.substring(0 until colonIndex)
                        }
                        else -> {}
                    }
                }
            }
            if (SchemeType.from(this.scheme()).isSpecial()) {
                this.setHostInternal(when (val tryResult = Host.parseCow(hostSubstr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }, Option.None<UShort?>())
            } else {
                this.setHostInternal(when (val tryResult = Host.parseOpaqueCow(hostSubstr)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }, Option.None<UShort?>())
            }
        } else if (this.hasHost()) {
            if (schemeType.isSpecial() && !schemeType.isFile()) {
                return Result.Err<Unit, ParseError>(ParseError.EmptyHost)
            } else if (this.serialization.len() == this.pathStart.toInt()) {
                this.serialization.push('/')
            }
            check(this.byteAt(this.schemeEnd) == 58u.toUByte())
            check(this.byteAt(this.pathStart) == 47u.toUByte())
            val newPathStart =
                if (schemeType.isFile()) {
                    this.schemeEnd + 3u
                } else {
                    this.schemeEnd + 1u
                }
            this.serialization.drain(run { val rStart: Int = newPathStart.toInt(); val rEnd: Int = this.pathStart.toInt(); object : RangeBounds<Int> { override fun startBound(): Bound<Int> = Bound.Included(rStart); override fun endBound(): Bound<Int> = Bound.Excluded(rEnd) } })
            val offset = this.pathStart - newPathStart
            this.pathStart = newPathStart
            this.usernameEnd = newPathStart
            this.hostStart = newPathStart
            this.hostEnd = newPathStart
            this.port = null
            when (val matchVal1 = this.queryStart) {
                null -> {}
                else -> {
                    var index = matchVal1
                    index -= offset
                }
            }
            when (val matchVal2 = this.fragmentStart) {
                null -> {}
                else -> {
                    var index1 = matchVal2
                    index1 -= offset
                }
            }
        }
        return Result.Ok<Unit, ParseError>(Unit)
    }

    /**
     * optNewPort: None means leave unchanged, Some(None) means remove any port number.
     */
    public open fun setHostInternal(host: Host<String>, optNewPort: Option<UShort?>) {
        val oldSuffixPos =
            if (optNewPort.isSome()) {
                this.pathStart
            } else {
                this.hostEnd
            }
        val suffix = RustAllocString.from(this.slice(oldSuffixPos until Int.MAX_VALUE))
        this.serialization.truncate(this.hostStart.toInt())
        if (!this.hasAuthority()) {
            check(this.slice(this.schemeEnd until this.hostStart) == ":")
            check(this.usernameEnd == this.hostStart)
            this.serialization.push('/')
            this.serialization.push('/')
            this.usernameEnd += 2u
            this.hostStart += 2u
        }
        this.serialization.pushStr("$host")
        this.hostEnd = toU32(this.serialization.len()).unwrap()
        this.host = HostInternal.from(host)
        if (optNewPort is Option.Some) {
            val newPort = optNewPort.value
            this.port = newPort
            if (newPort != null) {
                val port = newPort
                this.serialization.pushStr(":$port")
            }
        }
        val newSuffixPos = toU32(this.serialization.len()).unwrap()
        this.serialization.pushStr(suffix.asStr())
        val adjust =
            { index: RustMutableReference<UInt> ->
                index -= oldSuffixPos
                index += newSuffixPos
            }
        adjust(RustMutableReference(allocateNativeCell(this.pathStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        when (val matchVal = this.queryStart) {
            null -> {}
            else -> {
                val index = matchVal
                adjust(index)
            }
        }
        when (val matchVal1 = this.fragmentStart) {
            null -> {}
            else -> {
                val index1 = matchVal1
                adjust(index1)
            }
        }
    }

    /**
     * Change this URL’s host to the given IP address.
     *
     * If this URL is cannot-be-a-base, do nothing and return `Err`.
     *
     * Compared to `Url.setHost`, this skips the host parser.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("http://example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * url.setIpHost("127.0.0.1".parse().unwrap())
     * check(url.hostStr() == "127.0.0.1")
     * check(url.asStr() == "http://127.0.0.1/")
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot change URL's from mailto(cannot-be-base) to ip:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rms@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setIpHost("127.0.0.1".parse().unwrap())
     * check(url.asStr() == "mailto:rms@example.com")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setIpHost(address: IpAddr): Result<Unit, Unit> {
        if (this.cannotBeABase()) {
            return Result.Err<Unit, Unit>(Unit)
        }
        val address3 =
            when (address) {
                is IpAddr.V4 -> {
                    val (address1) = address
                    Host.Ipv4(address1)
                }
                is IpAddr.V6 -> {
                    val (address2) = address
                    Host.Ipv6(address2)
                }
            }
        this.setHostInternal(address3, Option.None<UShort?>())
        return Result.Ok<Unit, Unit>(Unit)
    }

    /**
     * Change this URL’s password.
     *
     * If this URL is cannot-be-a-base or does not have a host, do nothing and return `Err`.
     *
     * # Examples
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rmz@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setPassword("secretPassword")
     * check(result.isErr())
     * var url1 = when (val tryResult = Url.parse("ftp://user1:secret1@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result1 = url1.setPassword("secretPassword")
     * check(url1.password() == "secretPassword")
     * var url2 = when (val tryResult = Url.parse("ftp://user2:@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result2 = url2.setPassword("secret2")
     * check(result2.isOk())
     * check(url2.password() == "secret2")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setPassword(password: String?): Result<Unit, Unit> {
        // hasHost implies !cannotBeABase
        if (!this.hasHost() || this.host() == Host.Domain("") || this.scheme() == "file") {
            return Result.Err<Unit, Unit>(Unit)
        }
        val password1 = (password ?: "")
        if (!password1.isEmpty()) {
            val hostAndAfter = RustAllocString.from(this.slice(this.hostStart until Int.MAX_VALUE))
            this.serialization.truncate(this.usernameEnd.toInt())
            this.serialization.push(':')
            this.serialization.extend(utf8PercentEncode(password1, USERINFO))
            this.serialization.push('@')
            val oldHostStart = this.hostStart
            val newHostStart = toU32(this.serialization.len()).unwrap()
            val adjust =
                { index: RustMutableReference<UInt> ->
                    index -= oldHostStart
                    index += newHostStart
                }
            this.hostStart = newHostStart
            adjust(RustMutableReference(allocateNativeCell(this.hostEnd, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
            adjust(RustMutableReference(allocateNativeCell(this.pathStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
            when (val matchVal = this.queryStart) {
                null -> {}
                else -> {
                    val index = matchVal
                    adjust(index)
                }
            }
            when (val matchVal1 = this.fragmentStart) {
                null -> {}
                else -> {
                    val index1 = matchVal1
                    adjust(index1)
                }
            }
            this.serialization.pushStr(hostAndAfter.asStr())
        } else if (this.byteAt(this.usernameEnd) == 58u.toUByte()) {
            // If there is a password to remove
            val hasUsernameOrPassword = this.byteAt(this.hostStart - 1u) == 64u.toUByte()
            check(hasUsernameOrPassword)
            val usernameStart = this.schemeEnd + 3u
            val emptyUsername = usernameStart == this.usernameEnd
            val start = this.usernameEnd
            // Remove the ':'
            val end =
                if (emptyUsername) {
                    this.hostStart
                    // Remove the '@' as well
                } else {
                    this.hostStart - 1u
                    // Keep the '@' to separate the username from the host
                }
            this.serialization.drain(run { val rStart: Int = start.toInt(); val rEnd: Int = end.toInt(); object : RangeBounds<Int> { override fun startBound(): Bound<Int> = Bound.Included(rStart); override fun endBound(): Bound<Int> = Bound.Excluded(rEnd) } })
            val offset = end - start
            this.hostStart -= offset
            this.hostEnd -= offset
            this.pathStart -= offset
            when (val matchVal2 = this.queryStart) {
                null -> {}
                else -> {
                    var index2 = matchVal2
                    index2 -= offset
                }
            }
            when (val matchVal3 = this.fragmentStart) {
                null -> {}
                else -> {
                    var index3 = matchVal3
                    index3 -= offset
                }
            }
        }
        return Result.Ok<Unit, Unit>(Unit)
    }

    /**
     * Change this URL’s username.
     *
     * If this URL is cannot-be-a-base or does not have a host, do nothing and return `Err`.
     * # Examples
     *
     * Cannot setup username from mailto(cannot-be-base)
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rmz@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setUsername("user1")
     * check(url.asStr() == "mailto:rmz@example.com")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     *
     * Setup username to user1
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("ftp://:secre1@example.com/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setUsername("user1")
     * check(result.isOk())
     * check(url.username() == "user1")
     * check(url.asStr() == "ftp://user1:secre1@example.com/")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setUsername(username: String): Result<Unit, Unit> {
        // hasHost implies !cannotBeABase
        if (!this.hasHost() || this.host() == Host.Domain("") || this.scheme() == "file") {
            return Result.Err<Unit, Unit>(Unit)
        }
        val usernameStart = this.schemeEnd + 3u
        check(this.slice(this.schemeEnd until usernameStart) == "://")
        if (this.slice(usernameStart until this.usernameEnd) == username) {
            return Result.Ok<Unit, Unit>(Unit)
        }
        val afterUsername = RustAllocString.from(this.slice(this.usernameEnd until Int.MAX_VALUE))
        this.serialization.truncate(usernameStart.toInt())
        this.serialization.extend(utf8PercentEncode(username, USERINFO))
        var removedBytes = this.usernameEnd
        this.usernameEnd = toU32(this.serialization.len()).unwrap()
        var addedBytes = this.usernameEnd
        val newUsernameIsEmpty = this.usernameEnd == usernameStart
        run {
            val matchVal = Pair(newUsernameIsEmpty, afterUsername.chars().next())
            when {
                matchVal.first == true && matchVal.second != null && matchVal.second == '@' -> {
                    removedBytes += 1u
                    this.serialization.pushStr(afterUsername[1 until afterUsername.size])
                }
                matchVal.first == false && matchVal.second != null && matchVal.second == '@' -> {
                    this.serialization.pushStr(afterUsername.asStr())
                }
                matchVal.second != null && matchVal.second == ':' -> {
                    this.serialization.pushStr(afterUsername.asStr())
                }
                matchVal.first == true -> {
                    this.serialization.pushStr(afterUsername.asStr())
                }
                else -> {
                    addedBytes += 1u
                    this.serialization.push('@')
                    this.serialization.pushStr(afterUsername.asStr())
                }
            }
        }
        val adjust =
            { index: RustMutableReference<UInt> ->
                index -= removedBytes
                index += addedBytes
            }
        adjust(RustMutableReference(allocateNativeCell(this.hostStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        adjust(RustMutableReference(allocateNativeCell(this.hostEnd, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        adjust(RustMutableReference(allocateNativeCell(this.pathStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        when (val matchVal1 = this.queryStart) {
            null -> {}
            else -> {
                val index = matchVal1
                adjust(index)
            }
        }
        when (val matchVal2 = this.fragmentStart) {
            null -> {}
            else -> {
                val index1 = matchVal2
                adjust(index1)
            }
        }
        return Result.Ok<Unit, Unit>(Unit)
    }

    /**
     * Change this URL’s scheme.
     *
     * Do nothing and return `Err` under the following circumstances:
     *
     * * If the new scheme is not in `[a - zA - Z][a - zA - Z0 - 9 +.-] +`
     * * If this URL is cannot-be-a-base and the new scheme is one of
     *   `http`, `https`, `ws`, `wss` or `ftp`
     * * If either the old or new scheme is `http`, `https`, `ws`,
     *   `wss` or `ftp` and the other is not one of these
     * * If the new scheme is `file` and this URL includes credentials
     *   or has a non-null port
     * * If this URL's scheme is `file` and its host is empty or null
     *
     * See also [the URL specification's section on legal scheme state
     * overrides](https://url.spec.whatwg.org/#scheme-state).
     *
     * # Examples
     *
     * Change the URL’s scheme from `https` to `http`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("http")
     * check(url.asStr() == "http://example.net/")
     * check(result.isOk())
     * return Result.Ok(Unit)
     * ```
     * Change the URL’s scheme from `foo` to `bar`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("foo://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("bar")
     * check(url.asStr() == "bar://example.net")
     * check(result.isOk())
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot change URL’s scheme from `https` to `foõ`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("https://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("foõ")
     * check(url.asStr() == "https://example.net/")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     *
     * Cannot change URL’s scheme from `mailto` (cannot-be-a-base) to `https`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("mailto:rms@example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("https")
     * check(url.asStr() == "mailto:rms@example.net")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     * Cannot change the URL’s scheme from `foo` to `https`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("foo://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("https")
     * check(url.asStr() == "foo://example.net")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     * Cannot change the URL’s scheme from `http` to `foo`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     *
     * var url = when (val tryResult = Url.parse("http://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val result = url.setScheme("foo")
     * check(url.asStr() == "http://example.net/")
     * check(result.isErr())
     * return Result.Ok(Unit)
     * ```
     */
    public open fun setScheme(scheme: String): Result<Unit, Unit> {
        val parser = Parser.forSetter(RustAllocString.new())
        val remaining = when (val tryResult = parser.parseScheme(Input.newNoTrim(scheme))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, Unit>(tryResult.errValue()) }
        val newSchemeType = SchemeType.from(parser.serialization)
        val oldSchemeType = SchemeType.from(this.scheme())
        // If url’s scheme is a special scheme and buffer is not a special scheme, then return.
        if ((newSchemeType.isSpecial() && !oldSchemeType.isSpecial()) || (!newSchemeType.isSpecial() && oldSchemeType.isSpecial()) || (newSchemeType.isFile() && this.hasAuthority())) {
            return Result.Err<Unit, Unit>(Unit)
        }
        if (!remaining.isEmpty() || (!this.hasHost() && newSchemeType.isSpecial())) {
            return Result.Err<Unit, Unit>(Unit)
        }
        val oldSchemeEnd = this.schemeEnd
        val newSchemeEnd = toU32(parser.serialization.len()).unwrap()
        val adjust =
            { index: RustMutableReference<UInt> ->
                index -= oldSchemeEnd
                index += newSchemeEnd
            }
        this.schemeEnd = newSchemeEnd
        adjust(RustMutableReference(allocateNativeCell(this.usernameEnd, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        adjust(RustMutableReference(allocateNativeCell(this.hostStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        adjust(RustMutableReference(allocateNativeCell(this.hostEnd, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        adjust(RustMutableReference(allocateNativeCell(this.pathStart, PrimitiveLayouts.U32), PrimitiveLayouts.U32))
        when (val matchVal = this.queryStart) {
            null -> {}
            else -> {
                val index = matchVal
                adjust(index)
            }
        }
        when (val matchVal1 = this.fragmentStart) {
            null -> {}
            else -> {
                val index1 = matchVal1
                adjust(index1)
            }
        }
        parser.serialization.pushStr(this.slice(oldSchemeEnd until Int.MAX_VALUE))
        this.serialization = parser.serialization
        // Update the port so it can be removed
        // If it is the scheme's default
        // we don't mind it silently failing
        // if there was no port in the first place
        val previousPort = this.port()
        this.setPort(previousPort)
        return Result.Ok<Unit, Unit>(Unit)
    }

    /**
     * Serialize with Serde using the internal representation of the `Url` struct.
     *
     * The corresponding `deserializeInternal` method sacrifices some invariant-checking
     * for speed, compared to the `Deserialize` trait impl.
     *
     * This method is only available if the `serde` Cargo feature is enabled.
     */
    public open fun <S> serializeInternal(serializer: S): Result<Ok, Error> where S : io.github.kotlinmania.serdecore.ser.Serializer {
        // Destructuring first lets us ensure that adding or removing fields forces this method
        // to be updated
        val serialization = this.serialization
        val schemeEnd = this.schemeEnd
        val usernameEnd = this.usernameEnd
        val hostStart = this.hostStart
        val hostEnd = this.hostEnd
        val host = this.host
        val port = this.port
        val pathStart = this.pathStart
        val queryStart = this.queryStart
        val fragmentStart = this.fragmentStart
        return listOf(serialization, schemeEnd, usernameEnd, hostStart, hostEnd, host, port, pathStart, queryStart, fragmentStart).serialize(serializer)
    }

    // Private helper methods:
    public open fun <R> slice(range: R): String where R : RangeArg = range.sliceOf(this.serialization.asStr())

    public open fun byteAt(i: UInt): UByte = this.serialization.asBytes()[i.toInt()]

    /**
     * Display the serialization of this URL.
     */
    public open fun fmt(formatter: StringBuilder): Result<Unit, io.github.kotlinmania.rustlang.core.fmt.Error> = run { formatter.append(this.serialization.asStr()); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }

    /**
     * Debug the serialization of this URL.
     */
    public open fun fmtDebug(formatter: StringBuilder): Result<Unit, io.github.kotlinmania.rustlang.core.fmt.Error> = run { DebugStruct(formatter, "Url").field("scheme", this.scheme()).field("cannot_be_a_base", this.cannotBeABase()).field("username", this.username()).field("password", this.password()).field("host", this.host()).field("port", this.port()).field("path", this.path()).field("query", this.query()).field("fragment", this.fragment()).finish(); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }

    /**
     * URLs compare like their serialization.
     */

    /**
     * URLs compare like their serialization.
     */
    public open fun eq(other: Url): Boolean = this.serialization == other.serialization

    /**
     * URLs compare like their serialization.
     */
    public open fun cmp(other: Url): Ordering = this.serialization.cmp(other.serialization)

    /**
     * URLs compare like their serialization.
     */
    public open fun partialCmp(other: Url): Ordering? = this.cmp(other)

    /**
     * URLs hash like their serialization.
     */
    public override fun hashCode(): Int {
        var state = 0
        state = 31 * state + this.serialization.hashCode()
        return state
    }

    /**
     * Return the serialization of this URL.
     */
    public override fun asRef(): String = this.serialization.asStr()

    /**
     * Serializes this URL into a `serde` stream.
     *
     * This implementation is only available if the `serde` Cargo feature is enabled.
     */
    public open fun <S> serialize(serializer: S): Result<Ok, Error> where S : io.github.kotlinmania.serdecore.ser.Serializer = serializer.serializeStr(this.asStr())

    public open operator fun compareTo(other: Url): Int = when (this.cmp(other)) { Ordering.Less -> -1; Ordering.Greater -> 1; Ordering.Equal -> 0 }

    public companion object {
        /**
         * Parse an absolute URL from a string.
         *
         * # Examples
         *
         * ```kotlin
         * import io.github.kotlinmania.rustlang.core.net.*
         * import io.github.kotlinmania.rustlang.core.result.Result
         *
         * val url = when (val tryResult = Url.parse("https://example.net")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
         * return Result.Ok(Unit)
         * ```
         *
         * # Errors
         *
         * If the function can not parse an absolute URL from the given string,
         * a [ParseError] variant will be returned.
         *
         * [ParseError]: enum.ParseError.html
         */
        public fun parse(input: String): Result<Url, ParseError> = Url.options().parse(input)

        /**
         * Parse an absolute URL from a string and add params to its query string.
         *
         * Existing params are not removed.
         *
         * # Examples
         *
         * ```kotlin
         * import io.github.kotlinmania.rustlang.core.net.*
         * import io.github.kotlinmania.rustlang.core.result.Result
         *
         * val url = when (val tryResult = Url.parseWithParams("https://example.net?dont=clobberme", listOf(Pair("lang", "rust"), Pair("browser", "servo")))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
         * check("https://example.net/?dont=clobberme&lang=rust&browser=servo" == url.asStr())
         * return Result.Ok(Unit)
         * ```
         *
         * # Errors
         *
         * If the function can not parse an absolute URL from the given string,
         * a [ParseError] variant will be returned.
         *
         * [ParseError]: enum.ParseError.html
         */
        public fun <I> parseWithParams(input: String, iter: I): Result<Url, ParseError> {
            val url = Url.options().parse(input)
            if (url is Result.Ok) {
                val url1 = url.okValue()
                url1.queryPairsMut().extendPairs(iter)
            }
            return url
        }

        /**
         * Return a default `ParseOptions` that can fully configure the URL parser.
         *
         * # Examples
         *
         * Get default `ParseOptions`, then change base url
         *
         * ```kotlin
         * import io.github.kotlinmania.rustlang.core.net.*
         * import io.github.kotlinmania.rustlang.core.result.Result
         *
         * val options = Url.options()
         * val api = when (val tryResult = Url.parse("https://api.example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
         * val baseUrl = options.baseUrl(api)
         * val versionUrl = when (val tryResult = baseUrl.parse("version.json")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
         * check(versionUrl.asStr() == "https://api.example.com/version.json")
         * return Result.Ok(Unit)
         * ```
         */
        public fun options(): ParseOptions = ParseOptions(baseUrl = null, encodingOverride = null, violationFn = null)

        /**
         * Serialize with Serde using the internal representation of the `Url` struct.
         *
         * The corresponding `deserializeInternal` method sacrifices some invariant-checking
         * for speed, compared to the `Deserialize` trait impl.
         *
         * This method is only available if the `serde` Cargo feature is enabled.
         */
        public fun <D> deserializeInternal(deserializer: D): Result<Url, Error> where D : Deserializer {
            val tupleVal = when (val tryResult = Deserialize.deserialize(deserializer)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Url, Error>(tryResult.errValue()) }
            val serialization = tupleVal[0]
            val schemeEnd = tupleVal[1]
            val usernameEnd = tupleVal[2]
            val hostStart = tupleVal[3]
            val hostEnd = tupleVal[4]
            val host = tupleVal[5]
            val port = tupleVal[6]
            val pathStart = tupleVal[7]
            val queryStart = tupleVal[8]
            val fragmentStart = tupleVal[9]
            val url = Url(serialization = serialization, schemeEnd = schemeEnd, usernameEnd = usernameEnd, hostStart = hostStart, hostEnd = hostEnd, host = host, port = port, pathStart = pathStart, queryStart = queryStart, fragmentStart = fragmentStart)
            if (false) {
                when (val tryResult = url.checkInvariants().mapErr(Error::custom)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Url, Error>(tryResult.errValue()) }
            }
            return Result.Ok<Url, Error>(url)
        }

        /**
         * Parse a string as an URL, without a base URL or encoding override.
         */
        public fun fromStr(input: String): Result<Url, ParseError> = Url.parse(input)

        public fun tryFrom(s: String): Result<Url, ParseError> = Url.parse(s)

        /**
         * Deserializes this URL from a `serde` stream.
         *
         * This implementation is only available if the `serde` Cargo feature is enabled.
         */
        public fun <D> deserialize(deserializer: D): Result<Url, Error> where D : Deserializer {
            open class UrlVisitor : Visitor {
                public open fun expecting(formatter: StringBuilder): Result<Unit, io.github.kotlinmania.rustlang.core.fmt.Error> = run { formatter.append("a string representing an URL"); Result.Ok<Unit, io.github.kotlinmania.rustlang.core.fmt.Error>(Unit) }

                public open fun <E> visitStr(s: String): Result<Url, E> where E : Error = Url.parse(s).mapErr({ err -> Error.custom(RustAllocString.from("$err: $s")) })
            }
            return deserializer.deserializeStr(UrlVisitor())
        }
    }
}

/**
 * Full configuration for the URL parser.
 */
public open class ParseOptions(
    internal var baseUrl: Url?,
    internal var encodingOverride: EncodingOverride,
    public var violationFn: (SyntaxViolation) -> Unit?,
) {
    public open fun clone(): ParseOptions = ParseOptions(baseUrl, encodingOverride, violationFn)

    /**
     * Change the base URL
     *
     * See the notes of [Url.join] for more details about how this base is considered
     * when parsing.
     */
    public open fun baseUrl(new: Url?): ParseOptions {
        this.baseUrl = new
        return this
    }

    /**
     * Override the character encoding of query strings.
     * This is a legacy concept only relevant for HTML.
     */
    public open fun encodingOverride(new: EncodingOverride): ParseOptions {
        this.encodingOverride = new
        return this
    }

    /**
     * Call the provided function or closure for a non-fatal `SyntaxViolation`
     * when it occurs during parsing. Note that since the provided function is
     * `Fn`, the caller might need to utilize _interior mutability_, such as with
     * a `RefCell`, to collect the violations.
     *
     * ## Example
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.cell.RefCell
     * import io.github.kotlinmania.rustlang.core.net.*
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import parser.SyntaxViolation
     *
     * val violations = RefCell.new(Vec.new())
     * val url = when (val tryResult = Url.options().syntaxViolationCallback({ v -> violations.borrowMut().push(v) }).parse("https:////example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * check(url.asStr() == "https://example.com/")
     * check(violations.intoInner() == Vec.from(listOf(SyntaxViolation.ExpectedDoubleSlash)))
     * return Result.Ok(Unit)
     * ```
     */
    public open fun syntaxViolationCallback(new: (SyntaxViolation) -> Unit?): ParseOptions {
        this.violationFn = new
        return this
    }

    /**
     * Parse an URL string with the configuration so far.
     */
    public open fun parse(input: String): Result<Url, ParseError> = Parser(serialization = RustAllocString.withCapacity(input.length).asStr(), baseUrl = this.baseUrl, queryEncodingOverride = this.encodingOverride, violationFn = this.violationFn, context = Context.UrlParser).parseUrl(input)

    public companion object
}

/**
 * Implementation detail of `Url.queryPairsMut`. Typically not used directly.
 */
public open class UrlQuery(
    public var url: Url?,
    public var fragment: RustAllocString?,
) : Target, AutoCloseable {
    override fun close() {
        this.drop()
    }

    // `asMutString` string here exposes the internal serialization of an `Url`,
    // which should not be exposed to users.
    // We achieve that by not giving users direct access to `UrlQuery`:
    // * Its fields are private
    // (and so can not be constructed with struct literal syntax outside of this crate),
    // * It has no constructor
    // * It is only visible (on the type level) to users in the return type of
    // `Url.queryPairsMut` which is `Serializer<UrlQuery>`
    // * `Serializer` keeps its target in a private field
    // * Unlike in other `Target` impls, `UrlQuery.finished` does not return `Self`.
    public open fun asMutString(): RustAllocString = this.url!!.serialization

    public open fun finish(): Url {
        val url = (this.url.also { this.url = null })!!
        url.restoreAlreadyParsedFragment(this.fragment.also { this.fragment = null })
        return url
    }

    public open fun drop() {
        when (val matchVal = this.url.also { this.url = null }) {
            null -> {}
            else -> {
                val url = matchVal
                url.restoreAlreadyParsedFragment(this.fragment.also { this.fragment = null })
            }
        }
    }

    public companion object
}
