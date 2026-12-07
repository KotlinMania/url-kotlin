// port-lint: source quirks.rs
package io.github.kotlinmania.url

public data class InternalComponents(
    public val schemeEnd: Int,
    public val usernameEnd: Int,
    public val hostStart: Int,
    public val hostEnd: Int,
    public val port: Int?,
    public val pathStart: Int,
    public val queryStart: Int?,
    public val fragmentStart: Int?,
)

public fun internalComponents(url: Url): InternalComponents =
    InternalComponents(
        schemeEnd = url.schemeEnd,
        usernameEnd = url.usernameEnd,
        hostStart = url.hostStart,
        hostEnd = url.hostEnd,
        port = url.port,
        pathStart = url.pathStart,
        queryStart = url.queryStart,
        fragmentStart = url.fragmentStart,
    )

internal object Quirks {
    fun isSpecialScheme(scheme: String): Boolean =
        scheme.lowercase() in specialSchemes

    fun defaultPort(scheme: String): Int? =
        io.github.kotlinmania.url
            .defaultPort(scheme)
}

internal fun setHref(url: Url, input: String): ParseResult<Unit> {
    val parsed = Url.parse(input)
    if (parsed.isFailure) return ParseResult.failure(parsed.exceptionOrNull() ?: ParseError.ParseFailed)
    val parsedUrl = parsed.getOrThrow()
    url.serialization = parsedUrl.serialization
    url.schemeEnd = parsedUrl.schemeEnd
    url.usernameEnd = parsedUrl.usernameEnd
    url.hostStart = parsedUrl.hostStart
    url.hostEnd = parsedUrl.hostEnd
    url.host = parsedUrl.host
    url.port = parsedUrl.port
    url.pathStart = parsedUrl.pathStart
    url.queryStart = parsedUrl.queryStart
    url.fragmentStart = parsedUrl.fragmentStart
    return ParseResult.success(Unit)
}

fun domainToAscii(domain: String): String =
    Idna.domainToAscii(domain).orEmpty()

fun domainToUnicode(domain: String): String {
    val ascii = Idna.domainToAscii(domain) ?: return ""
    return Idna.domainToUnicode(ascii)
}

fun href(url: Url): String = url.asStr()

fun origin(url: Url): String = url.origin().toString()

fun protocol(url: Url): String = url.scheme() + ":"

fun setProtocol(url: Url, newProtocol: String) {
    val clean = newProtocol.substringBefore(":")
    url.setScheme(clean)
}

fun username(url: Url): String = url.username()

fun setUsername(url: Url, newUsername: String) {
    url.setUsername(newUsername)
}

fun password(url: Url): String = url.password().orEmpty()

fun setPassword(url: Url, newPassword: String) {
    url.setPassword(if (newPassword.isEmpty()) null else newPassword)
}

fun host(url: Url): String = url.hostStr().orEmpty()

fun setHost(url: Url, newHost: String): ParseResult<Unit> {
    if (url.cannotBeABase()) return ParseResult.failure(ParseError.CannotSetHost)
    if (newHost.isEmpty()) {
        if (url.isSpecial() && url.scheme() != "file") return ParseResult.failure(ParseError.EmptyHost)
        return url.setHost(newHost)
    }

    val hostOnly: String
    val portStr: String?
    if (newHost.startsWith("[")) {
        val closeIdx = newHost.indexOf(']')
        if (closeIdx < 0) return ParseResult.failure(ParseError.InvalidIpv6Address)
        hostOnly = newHost.substring(0, closeIdx + 1)
        val rest = newHost.substring(closeIdx + 1)
        when {
            rest.isEmpty() -> {
                portStr = null
            }
            rest.startsWith(":") -> {
                portStr = rest.substring(1)
            }
            else -> {
                return ParseResult.failure(ParseError.InvalidIpv6Address)
            }
        }
    } else {
        val colonIdx = newHost.indexOf(':')
        when {
            colonIdx == 0 -> return ParseResult.failure(ParseError.InvalidDomainCharacter)
            colonIdx > 0 -> {
                hostOnly = newHost.substring(0, colonIdx)
                portStr = newHost.substring(colonIdx + 1)
            }
            else -> {
                hostOnly = newHost
                portStr = null
            }
        }
    }

    val parsedHost = if (url.isSpecial()) Host.parse(hostOnly) else Host.parseOpaque(hostOnly)
    if (parsedHost.isFailure) return ParseResult.failure(parsedHost.exceptionOrNull() ?: ParseError.InvalidDomainCharacter)

    var hasExplicitPort = false
    var optPort: Int? = null
    if (portStr != null && portStr.isNotEmpty()) {
        if (portStr.any { it !in '0'..'9' }) return ParseResult.failure(ParseError.InvalidPort)
        val parsedPort = portStr.toLongOrNull() ?: return ParseResult.failure(ParseError.InvalidPort)
        if (parsedPort !in 0L..65535L) return ParseResult.failure(ParseError.InvalidPort)
        hasExplicitPort = true
        val p = parsedPort.toInt()
        optPort = if (p == defaultPort(url.scheme())) null else p
    }

    val hostValue = parsedHost.getOrThrow()
    val domainStr =
        when (hostValue) {
            is Host.Domain<*> -> hostValue.domain as? String
            else -> null
        }
    if (domainStr == "") {
        val hasCreds = url.username().isNotEmpty() || (url.password()?.isNotEmpty() == true)
        if (hasCreds || optPort != null || url.port != null) return ParseResult.failure(ParseError.EmptyHost)
    }

    if (hasExplicitPort) {
        url.setHostInternal(hostValue, null)
        url.setPortInternal(optPort)
    } else {
        url.setHostInternal(hostValue, null)
    }
    return ParseResult.success(Unit)
}

fun hostname(url: Url): String = url.hostStr().orEmpty()

fun setHostname(url: Url, newHostname: String): ParseResult<Unit> {
    if (url.cannotBeABase()) return ParseResult.failure(ParseError.CannotSetHost)

    if (newHostname.isEmpty() && url.isSpecial() && url.scheme() != "file") {
        return ParseResult.failure(ParseError.EmptyHost)
    }

    val parsedHost = if (url.isSpecial()) Host.parse(newHostname) else Host.parseOpaque(newHostname)
    if (parsedHost.isFailure) return ParseResult.failure(parsedHost.exceptionOrNull() ?: ParseError.InvalidDomainCharacter)

    val host = parsedHost.getOrThrow()
    val domainStr =
        when (host) {
            is Host.Domain<*> -> host.domain as? String
            else -> null
        }
    if (domainStr == "") {
        val schemeType = url.scheme()
        if (schemeType in specialSchemes && schemeType != "file") {
            return ParseResult.failure(ParseError.EmptyHost)
        }
        if (url.port != null || url.username().isNotEmpty() || (url.password()?.isNotEmpty() == true)) {
            return ParseResult.failure(ParseError.EmptyHost)
        }
    }

    url.setHostInternal(host, null)
    return ParseResult.success(Unit)
}

fun port(url: Url): String = url.slice(Position.BeforePort, Position.AfterPort)

fun setPort(url: Url, newPort: String): ParseResult<Unit> {
    if (!url.hasHost() || url.host() == Host.Domain("") || url.scheme() == "file") {
        return ParseResult.failure(ParseError.InvalidPort)
    }
    val portNum =
        if (newPort.isEmpty()) {
            null
        } else {
            if (newPort.any { it !in '0'..'9' }) return ParseResult.failure(ParseError.InvalidPort)
            val parsed = newPort.toLongOrNull() ?: return ParseResult.failure(ParseError.InvalidPort)
            if (parsed !in 0L..65535L) return ParseResult.failure(ParseError.InvalidPort)
            parsed.toInt()
        }

    val effectivePort = if (portNum != null && portNum == defaultPort(url.scheme())) null else portNum
    url.setPortInternal(effectivePort)
    return ParseResult.success(Unit)
}

fun pathname(url: Url): String = url.path()

fun setPathname(url: Url, newPathname: String) {
    if (url.cannotBeABase()) return
    if (newPathname.startsWith("/") || (url.isSpecial() && newPathname.startsWith("\\"))) {
        url.setPath(newPathname)
    } else if (url.isSpecial() || newPathname.isNotEmpty() || !url.hasHost()) {
        url.setPath("/$newPathname")
    } else {
        url.setPath(newPathname)
    }
}

fun search(url: Url): String = trim(url.slice(Position.AfterPath, Position.AfterQuery))

fun setSearch(url: Url, newSearch: String) {
    url.setQuery(
        when {
            newSearch.isEmpty() -> null
            newSearch.startsWith("?") -> newSearch.substring(1)
            else -> newSearch
        },
    )
}

fun hash(url: Url): String = trim(url.slice(Position.AfterQuery, Position.AfterFragment))

fun setHash(url: Url, newHash: String) {
    url.setFragment(
        when {
            newHash.isEmpty() -> null
            newHash.startsWith("#") -> newHash.substring(1)
            else -> newHash
        },
    )
}

private fun trim(s: String): String = if (s.length == 1) "" else s
