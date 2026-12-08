// port-lint: source quirks.rs
package io.github.kotlinmania.url.quirks

import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.mem.get
import io.github.kotlinmania.rustlang.core.option.Option
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.url.Url
import io.github.kotlinmania.url.host.Host
import io.github.kotlinmania.url.host.parse
import io.github.kotlinmania.url.parser.Context
import io.github.kotlinmania.url.parser.Input
import io.github.kotlinmania.url.parser.ParseError
import io.github.kotlinmania.url.parser.ParseResult
import io.github.kotlinmania.url.parser.Parser
import io.github.kotlinmania.url.parser.SchemeType
import io.github.kotlinmania.url.parser.defaultPort
import io.github.kotlinmania.url.parser.splitPrefix
import io.github.kotlinmania.url.slicing.Position

// Getters and setters for URL components implemented per <https://url.spec.whatwg.org/#api>
//
// Unless you need to be interoperable with web browsers,
// you probably want to use `Url` method instead.

/**
 * Internal components / offsets of a URL.
 *
 * https://user@pass:example.com:1234/foo/bar?baz#quux
 *      |      |    |          | ^^^^|       |   |
 *      |      |    |          | |   |       |   `----- fragmentStart
 *      |      |    |          | |   |       `--------- queryStart
 *      |      |    |          | |   `----------------- pathStart
 *      |      |    |          | `--------------------- port
 *      |      |    |          `----------------------- hostEnd
 *      |      |    `---------------------------------- hostStart
 *      |      `--------------------------------------- usernameEnd
 *      `---------------------------------------------- schemeEnd
 */
public open class InternalComponents(
    public var schemeEnd: UInt,
    public var usernameEnd: UInt,
    public var hostStart: UInt,
    public var hostEnd: UInt,
    public var port: UShort?,
    public var pathStart: UInt,
    public var queryStart: UInt?,
    public var fragmentStart: UInt?,
) {
    public open fun clone(): InternalComponents = InternalComponents(schemeEnd, usernameEnd, hostStart, hostEnd, port, pathStart, queryStart, fragmentStart)

    public companion object
}

/**
 * Internal component / parsed offsets of the URL.
 *
 * This can be useful for implementing efficient serialization
 * for the URL.
 */
public fun internalComponents(url: Url): InternalComponents = InternalComponents(schemeEnd = url.schemeEnd, usernameEnd = url.usernameEnd, hostStart = url.hostStart, hostEnd = url.hostEnd, port = url.port, pathStart = url.pathStart, queryStart = url.queryStart, fragmentStart = url.fragmentStart)

/**
 * <https://url.spec.whatwg.org/#dom-url-domaintoascii>
 */
public fun domainToAscii(domain: String): RustAllocString =
    run {
        val matchVal = Host.parse(domain)
        when {
            matchVal is Result.Ok && matchVal.okValue() is Host.Domain -> {
                val okValueVal = matchVal.okValue()
                check(okValueVal is Host.Domain)
                val (domain1) = okValueVal
                domain1
            }
            else -> RustAllocString.new()
        }
    }

/**
 * <https://url.spec.whatwg.org/#dom-url-domaintounicode>
 */
public fun domainToUnicode(domain: String): RustAllocString =
    run {
        val matchVal = Host.parse(domain)
        when {
            matchVal is Result.Ok && matchVal.okValue() is Host.Domain -> {
                val okValueVal = matchVal.okValue()
                check(okValueVal is Host.Domain)
                val (domain1) = okValueVal
                val (unicode, errors) = io.github.kotlinmania.idna.domainToUnicode(domain1)
                unicode
            }
            else -> RustAllocString.new()
        }
    }

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-href>
 */
public fun href(url: Url): String = url.asStr()

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-href>
 */
public fun setHref(url: Url, value: String): Result<Unit, ParseError> {
    var url1 = url
    url1 = when (val tryResult = Url.parse(value)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Unit, ParseError>(tryResult.errValue()) }
    return Result.Ok<Unit, ParseError>(Unit)
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-origin>
 */
public fun origin(url: Url): RustAllocString = url.origin().asciiSerialization()

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-protocol>
 */
public fun protocol(url: Url): String = url.asStr().substring(0 until url.scheme().length + (":").length)

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-protocol>
 */
public fun setProtocol(url: Url, newProtocol: String): Result<Unit, Unit> {
    var newProtocol1 = newProtocol
    // The scheme state in the spec ignores everything after the first `:`,
    // but `setScheme` errors if there is more.
    when (val matchVal = newProtocol1.indexOf(':').takeIf { it >= 0 }) {
        null -> {}
        else -> {
            val position = matchVal
            newProtocol1 = newProtocol1.substring(0 until position)
        }
    }
    return url.setScheme(newProtocol1)
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-username>
 */
public fun username(url: Url): String = url.username()

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-username>
 */
public fun setUsername(url: Url, newUsername: String): Result<Unit, Unit> = url.setUsername(newUsername)

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-password>
 */
public fun password(url: Url): String = (url.password() ?: "")

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-password>
 */
public fun setPassword(url: Url, newPassword: String): Result<Unit, Unit> =
    url.setPassword(if (newPassword.isEmpty()) {
        null
    } else {
        newPassword
    })

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-host>
 */
public fun host(url: Url): String = url[Position.BeforeHost until Position.AfterPort]

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-host>
 */
public fun setHost(url: Url, newHost: String): Result<Unit, Unit> {
    // If context object’s url’s cannot-be-a-base-URL flag is set, then return.
    if (url.cannotBeABase()) {
        return Result.Err<Unit, Unit>(Unit)
    }
    // Host parsing rules are strict,
    // We don't want to trim the input
    val input = Input.newNoTrim(newHost)
    val host: Any?
    val optPort: Any?
    run {
        val scheme = url.scheme()
        val schemeType = SchemeType.from(scheme)
        if (schemeType == SchemeType.File && newHost.isEmpty()) {
            url.setHostInternal(Host.Domain(""), null)
            return Result.Ok<Unit, Unit>(Unit)
        }
        when (val matchVal = Parser.parseHost(input, schemeType)) {
            is Result.Ok -> {
                val okValueVal = matchVal.okValue()
                val h = okValueVal.first
                val remaining = okValueVal.second
                host = h
                optPort = when (val matchVal1 = remaining.splitPrefix(':')) {
                    null -> {
                        null
                    }
                    else -> {
                        val remaining1 = matchVal1
                        if (remaining1.isEmpty()) {
                            null
                        } else {
                            Parser.parsePort(remaining1, { defaultPort(scheme) }, Context.Setter).ok()?.let({ (port, remaining2) -> port })
                        }
                    }
                }
            }
            else -> {
                return Result.Err<Unit, Unit>(Unit)
            }
        }
    }
    // Make sure we won't set an empty host to a url with a username or a port
    if (host == Host.Domain(RustAllocString.from("")) &&
        (!username(url).isEmpty() ||
            when {
                optPort is Option.Some && optPort.value != null -> true
                else -> false
            } || url.port() != null)) {
        return Result.Err<Unit, Unit>(Unit)
    }
    url.setHostInternal(host, optPort)
    return Result.Ok<Unit, Unit>(Unit)
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-hostname>
 */
public fun hostname(url: Url): String = (url.hostStr() ?: "")

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-hostname>
 */
public fun setHostname(url: Url, newHostname: String): Result<Unit, Unit> {
    if (url.cannotBeABase()) {
        return Result.Err<Unit, Unit>(Unit)
    }
    // Host parsing rules are strict we don't want to trim the input
    val input = Input.newNoTrim(newHostname)
    val schemeType = SchemeType.from(url.scheme())
    if (schemeType == SchemeType.File && newHostname.isEmpty()) {
        url.setHostInternal(Host.Domain(""), null)
        return Result.Ok<Unit, Unit>(Unit)
    }
    return when (val matchVal = Parser.parseHost(input, schemeType)) {
        is Result.Ok -> {
            val okValueVal = matchVal.okValue()
            val host = okValueVal.first
            val remaining = okValueVal.second
            if (remaining.startsWith(':')) {
                return Result.Err<Unit, Unit>(Unit)
            }
            if (host is Host.Domain) {
                val (h) = host
                if (h.isEmpty()) {
                    // Empty host on special not file url
                    if (SchemeType.from(url.scheme()) == SchemeType.SpecialNotFile || !port(url).isEmpty() || !url.username().isEmpty() || !(url.password() ?: "").isEmpty()) {
                        return Result.Err<Unit, Unit>(Unit)
                    }
                }
            }
            url.setHostInternal(host, null)
            Result.Ok<Unit, Unit>(Unit)
        }
        else -> {
            Result.Err<Unit, Unit>(Unit)
        }
    }
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-port>
 */
public fun port(url: Url): String = url[Position.BeforePort until Position.AfterPort]

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-port>
 */
public fun setPort(url: Url, newPort: String): Result<Unit, Unit> {
    val result: ParseResult<Pair<UShort?, Input>>
    run {
        // hasHost implies !cannotBeABase
        val scheme = url.scheme()
        if (!url.hasHost() || url.host() == Host.Domain("") || scheme == "file") {
            return Result.Err<Unit, Unit>(Unit)
        }
        result = Parser.parsePort(Input.newNoTrim(newPort), { defaultPort(scheme) }, Context.Setter)
    }
    return if (result is Result.Ok) {
        val okValueVal = result.okValue()
        val newPort1 = okValueVal.first
        url.setPortInternal(newPort1)
        Result.Ok<Unit, Unit>(Unit)
    } else {
        Result.Err<Unit, Unit>(Unit)
    }
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-pathname>
 */
public fun pathname(url: Url): String = url.path()

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-pathname>
 */
public fun setPathname(url: Url, newPathname: String) {
    if (url.cannotBeABase()) {
        return
    }
    if (newPathname.startsWith('/') || (SchemeType.from(url.scheme()).isSpecial() && newPathname.startsWith('\\'))) {
        url.setPath(newPathname)
    } else if (SchemeType.from(url.scheme()).isSpecial() || !newPathname.isEmpty() || !url.hasHost()) {
        val pathToSet = RustAllocString.from("/")
        pathToSet.pushStr(newPathname)
        url.setPath(pathToSet)
    } else {
        url.setPath(newPathname)
    }
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-search>
 */
public fun search(url: Url): String = trim(url[Position.AfterPath until Position.AfterQuery])

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-search>
 */
public fun setSearch(url: Url, newSearch: String) {
    url.setQuery(when {
        newSearch == "" -> null
        newSearch.startsWith('?') -> newSearch.substring(1)
        else -> newSearch
    })
}

/**
 * Getter for <https://url.spec.whatwg.org/#dom-url-hash>
 */
public fun hash(url: Url): String = trim(url[Position.AfterQuery until url.size])

/**
 * Setter for <https://url.spec.whatwg.org/#dom-url-hash>
 */
public fun setHash(url: Url, newHash: String) {
    url.setFragment(when {
        // If the given value is the empty string,
        // then set context object’s url’s fragment to null and return.
        newHash == "" -> null
        // Let input be the given value with a single leading U+0023 (#) removed, if any.
        newHash.startsWith('#') -> newHash.substring(1)
        else -> newHash
    })
}

internal fun trim(s: String): String =
    if (s.length == 1) {
        ""
    } else {
        s
    }
