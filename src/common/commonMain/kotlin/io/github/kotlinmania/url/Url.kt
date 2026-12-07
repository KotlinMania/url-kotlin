package io.github.kotlinmania.url

import io.github.kotlinmania.serde.SerdeError
import io.github.kotlinmania.serde.SerdeResult
import io.github.kotlinmania.serdecore.de.Deserialize
import io.github.kotlinmania.serdecore.de.Deserializer
import io.github.kotlinmania.serdecore.de.Visitor
import io.github.kotlinmania.serdecore.ser.Serialize
import io.github.kotlinmania.serdecore.ser.Serializer

public class ParseOptions(
    internal val baseUrl: Url? = null,
    internal val encodingOverride: ((String) -> String)? = null,
    internal val violationFn: ((SyntaxViolation) -> Unit)? = null,
) {
    public fun baseUrl(new: Url?): ParseOptions = ParseOptions(new, encodingOverride, violationFn)

    public fun encodingOverride(new: ((String) -> String)?): ParseOptions =
        ParseOptions(baseUrl, new, violationFn)

    public fun syntaxViolationCallback(new: ((SyntaxViolation) -> Unit)?): ParseOptions =
        ParseOptions(baseUrl, encodingOverride, new)

    public fun parse(input: String): ParseResult<Url> {
        val parser =
            Parser(
                baseUrl = baseUrl,
                queryEncodingOverride = encodingOverride,
                violationFn = violationFn,
                context = Context.UrlParser,
            )
        return parser.parseUrl(input)
    }
}

public class Url
    @PublishedApi
    internal constructor(
        @PublishedApi internal var serialization: String,
        @PublishedApi internal var schemeEnd: Int,
        @PublishedApi internal var usernameEnd: Int,
        @PublishedApi internal var hostStart: Int,
        @PublishedApi internal var hostEnd: Int,
        @PublishedApi internal var host: HostInternal,
        @PublishedApi internal var port: Int?,
        @PublishedApi internal var pathStart: Int,
        @PublishedApi internal var queryStart: Int?,
        @PublishedApi internal var fragmentStart: Int?,
    ) : Serialize {
        override fun <Ok> serialize(serializer: Serializer<Ok>): SerdeResult<Ok> =
            serializer.serializeStr(asStr())

        public companion object : Deserialize<Url> {
            override fun <D : Deserializer> deserialize(deserializer: D): SerdeResult<Url> =
                deserializer.deserializeStr(UrlVisitor)

            public fun parse(input: String): ParseResult<Url> = options().parse(input)

            public fun parseWithParams(
                input: String,
                pairs: Iterable<Pair<String, String>>,
            ): ParseResult<Url> {
                val url = options().parse(input)
                if (url.isSuccess) {
                    url
                        .getOrThrow()
                        .queryPairsMut()
                        .extendPairs(pairs)
                        .finish()
                }
                return url
            }

            public fun options(): ParseOptions = ParseOptions()

            public fun fromFilePath(path: String): ParseResult<Url> = pathToFileUrl(path)

            public fun fromDirectoryPath(path: String): ParseResult<Url> {
                val url = fromFilePath(path)
                if (url.isSuccess && !url.getOrThrow().serialization.endsWith("/")) {
                    val u = url.getOrThrow()
                    u.serialization += "/"
                    return ParseResult.success(u)
                }
                return url
            }
        }

        public fun join(input: String): ParseResult<Url> =
            ParseOptions(baseUrl = this).parse(input)

        public fun makeRelative(url: Url): String? {
            if (cannotBeABase()) return null
            if (scheme() != url.scheme() || host() != url.host() || port() != url.port()) return null

            val relative = StringBuilder()

            fun extractPathFilename(s: String): Pair<String, String> {
                val lastSlash = s.lastIndexOf('/')
                return if (lastSlash < 0) {
                    "" to s
                } else {
                    s.substring(0, lastSlash) to s.substring(lastSlash + 1)
                }
            }

            val (basePath, baseFilename) = extractPathFilename(path())
            val (urlPath, urlFilename) = extractPathFilename(url.path())

            val baseParts = basePath.split('/').dropLastWhile { it.isEmpty() }.toMutableList()
            val urlParts = urlPath.split('/').dropLastWhile { it.isEmpty() }.toMutableList()

            // Skip common prefix
            var i = 0
            while (i < baseParts.size && i < urlParts.size && baseParts[i] == urlParts[i]) {
                i++
            }

            // Add ".." for remaining base path segments
            for (j in i until baseParts.size) {
                if (baseParts[j].isEmpty()) break
                if (relative.isNotEmpty()) relative.append('/')
                relative.append("..")
            }

            // Append remaining url path segments
            for (j in i until urlParts.size) {
                if (relative.isNotEmpty()) relative.append('/')
                relative.append(urlParts[j])
            }

            // Add filename
            if (relative.isNotEmpty() || baseFilename != urlFilename) {
                if (urlFilename.isEmpty()) {
                    relative.append('/')
                } else {
                    if (relative.isNotEmpty()) relative.append('/')
                    relative.append(urlFilename)
                }
            }

            // Query and fragment from the other URL
            url.query()?.let { relative.append('?').append(it) }
            url.fragment()?.let { relative.append('#').append(it) }

            return relative.toString()
        }

        public fun asStr(): String = serialization

        public fun intoString(): String = serialization

        public fun slice(): String = serialization

        public fun slice(from: Position, to: Position): String {
            val start =
                when (from) {
                    Position.BeforeScheme -> {
                        0
                    }

                    Position.AfterScheme -> {
                        schemeEnd
                    }

                    Position.BeforeUsername -> {
                        if (hasAuthority()) schemeEnd + 3 else schemeEnd + 1
                    }

                    Position.AfterUsername -> {
                        usernameEnd
                    }

                    Position.BeforePassword -> {
                        if (password() != null) usernameEnd + 1 else usernameEnd
                    }

                    Position.AfterPassword -> {
                        if (password() != null) hostStart - 1 else hostStart
                    }

                    Position.BeforeHost -> {
                        hostStart
                    }

                    Position.AfterHost -> {
                        hostEnd
                    }

                    Position.BeforePort -> {
                        if (port != null) {
                            val colonIdx = serialization.indexOf(':', hostEnd)
                            if (colonIdx >= 0) colonIdx + 1 else hostEnd
                        } else {
                            hostEnd
                        }
                    }

                    Position.AfterPort -> {
                        val colonIdx = serialization.indexOf(':', hostEnd)
                        if (colonIdx >= 0) {
                            val afterColon = colonIdx + 1
                            val slashIdx = serialization.indexOf('/', afterColon).let { if (it < 0) serialization.length else it }
                            val qIdx = serialization.indexOf('?', afterColon).let { if (it < 0) serialization.length else it }
                            val hashIdx = serialization.indexOf('#', afterColon).let { if (it < 0) serialization.length else it }
                            minOf(slashIdx, qIdx, hashIdx)
                        } else {
                            hostEnd
                        }
                    }

                    Position.BeforePath -> {
                        pathStart
                    }

                    Position.AfterPath -> {
                        val qs = queryStart
                        val fs = fragmentStart
                        if (qs != null) {
                            qs
                        } else if (fs != null) {
                            fs
                        } else {
                            serialization.length
                        }
                    }

                    Position.BeforeQuery -> {
                        queryStart?.let { it + 1 } ?: (fragmentStart ?: serialization.length)
                    }

                    Position.AfterQuery -> {
                        fragmentStart ?: serialization.length
                    }

                    Position.BeforeFragment -> {
                        fragmentStart?.let { it + 1 } ?: serialization.length
                    }

                    Position.AfterFragment -> {
                        serialization.length
                    }
                }
            val end =
                when (to) {
                    Position.BeforeScheme -> {
                        0
                    }

                    Position.AfterScheme -> {
                        schemeEnd
                    }

                    Position.BeforeUsername -> {
                        if (hasAuthority()) schemeEnd + 3 else schemeEnd + 1
                    }

                    Position.AfterUsername -> {
                        usernameEnd
                    }

                    Position.BeforePassword -> {
                        if (password() != null) usernameEnd + 1 else usernameEnd
                    }

                    Position.AfterPassword -> {
                        if (password() != null) hostStart - 1 else hostStart
                    }

                    Position.BeforeHost -> {
                        hostStart
                    }

                    Position.AfterHost -> {
                        hostEnd
                    }

                    Position.BeforePort -> {
                        if (port != null) {
                            val colonIdx = serialization.indexOf(':', hostEnd)
                            if (colonIdx >= 0) colonIdx + 1 else hostEnd
                        } else {
                            hostEnd
                        }
                    }

                    Position.AfterPort -> {
                        val colonIdx = serialization.indexOf(':', hostEnd)
                        if (colonIdx >= 0) {
                            val afterColon = colonIdx + 1
                            val slashIdx = serialization.indexOf('/', afterColon).let { if (it < 0) serialization.length else it }
                            val qIdx = serialization.indexOf('?', afterColon).let { if (it < 0) serialization.length else it }
                            val hashIdx = serialization.indexOf('#', afterColon).let { if (it < 0) serialization.length else it }
                            minOf(slashIdx, qIdx, hashIdx)
                        } else {
                            hostEnd
                        }
                    }

                    Position.BeforePath -> {
                        pathStart
                    }

                    Position.AfterPath -> {
                        val qs = queryStart
                        val fs = fragmentStart
                        if (qs != null) {
                            qs
                        } else if (fs != null) {
                            fs
                        } else {
                            serialization.length
                        }
                    }

                    Position.BeforeQuery -> {
                        queryStart?.let { it + 1 } ?: (fragmentStart ?: serialization.length)
                    }

                    Position.AfterQuery -> {
                        fragmentStart ?: serialization.length
                    }

                    Position.BeforeFragment -> {
                        fragmentStart?.let { it + 1 } ?: serialization.length
                    }

                    Position.AfterFragment -> {
                        serialization.length
                    }
                }
            return serialization.substring(start, end)
        }

        public fun authority(): String {
            if (!hasAuthority()) return ""
            return serialization.substring(schemeEnd + 3, pathStart)
        }

        public fun checkInvariants(): String? {
            if (schemeEnd < 1) return "scheme_end < 1 for URL $serialization"
            if (!serialization.first().isLetter()) return "first char not alphabetic for URL $serialization"
            // Check scheme characters are valid
            val schemeChars = serialization.substring(1, schemeEnd)
            for (c in schemeChars) {
                if (!c.isLetterOrDigit() && c != '+' && c != '-' && c != '.') {
                    return "invalid scheme character '$c' for URL $serialization"
                }
            }
            if (serialization[schemeEnd] != ':') return "no ':' after scheme for URL $serialization"
            return null
        }

        public fun origin(): Origin = urlOrigin(this)

        public fun toFilePath(): ParseResult<String> = fileUrlToPath(this)

        public fun scheme(): String = serialization.substring(0, schemeEnd)

        public fun isSpecial(): Boolean =
            scheme().lowercase() in specialSchemes

        public fun hasAuthority(): Boolean =
            serialization.length > schemeEnd && serialization.substring(schemeEnd).startsWith("://")

        public fun cannotBeABase(): Boolean =
            serialization.length <= schemeEnd + 1 || serialization[schemeEnd + 1] != '/'

        public fun username(): String {
            val sepLen = "://".length
            return if (hasAuthority() && usernameEnd > schemeEnd + sepLen) {
                serialization.substring(schemeEnd + sepLen, usernameEnd)
            } else {
                ""
            }
        }

        public fun password(): String? {
            if (hasAuthority() && usernameEnd < serialization.length && serialization[usernameEnd] == ':') {
                return serialization.substring(usernameEnd + 1, hostStart - 1)
            }
            return null
        }

        public fun hasHost(): Boolean = host != HostInternal.None

        public fun hostStr(): String? =
            if (hasHost()) serialization.substring(hostStart, hostEnd) else null

        public fun host(): Host<String>? =
            when (host) {
                HostInternal.None -> null
                HostInternal.Domain -> Host.Domain(serialization.substring(hostStart, hostEnd))
                is HostInternal.Ipv4 -> Host.Ipv4((host as HostInternal.Ipv4).address)
                is HostInternal.Ipv6 -> Host.Ipv6((host as HostInternal.Ipv6).address)
            }

        public fun byteAt(index: Int): Byte? {
            if (index < 0 || index >= serialization.length) return null
            return serialization[index].code.toByte()
        }

        public fun domain(): String? =
            when (host) {
                HostInternal.Domain -> serialization.substring(hostStart, hostEnd)
                else -> null
            }

        public fun port(): Int? = port

        public fun portOrKnownDefault(): Int? =
            port ?: defaultPort(scheme())

        public fun path(): String {
            val qs = queryStart
            val fs = fragmentStart
            val ps = pathStart
            return when {
                qs != null -> serialization.substring(ps, qs)
                fs != null -> serialization.substring(ps, fs)
                else -> serialization.substring(ps)
            }
        }

        public fun pathSegments(): List<String>? {
            val p = path()
            return if (p.startsWith("/")) {
                p.substring(1).split('/').filter { it.isNotEmpty() || p != "/" }
            } else {
                null
            }
        }

        public fun query(): String? {
            val qs = queryStart
            val fs = fragmentStart
            return when {
                qs == null -> null
                fs == null -> serialization.substring(qs + 1)
                else -> serialization.substring(qs + 1, fs)
            }
        }

        public fun queryPairs(): List<Pair<String, String>> {
            val q = query() ?: return emptyList()
            return parseFormUrlencoded(q)
        }

        public fun fragment(): String? =
            fragmentStart?.let { serialization.substring(it + 1) }

        // --- Setters ---

        public fun setFragment(fragment: String?) {
            fragmentStart?.let {
                serialization = serialization.substring(0, it)
            }
            if (fragment != null) {
                val cleaned = fragment.filter { !asciiTabOrNewLine(it) }
                val encoded = PercentEncoding.utf8PercentEncode(cleaned, PercentEncoding::shouldEncodeFragment)
                fragmentStart = serialization.length
                serialization += "#$encoded"
            } else {
                fragmentStart = null
                stripTrailingSpacesFromOpaquePath()
            }
        }

        public fun setQuery(query: String?) {
            val savedFragment = takeFragment()
            queryStart?.let {
                serialization = serialization.substring(0, it)
                queryStart = null
            }
            if (query != null) {
                val cleaned = query.filter { !asciiTabOrNewLine(it) }
                val encoded =
                    PercentEncoding.utf8PercentEncode(
                        cleaned,
                        if (isSpecial()) {
                            PercentEncoding::shouldEncodeSpecialQuery
                        } else {
                            PercentEncoding::shouldEncodeQuery
                        },
                    )
                queryStart = serialization.length
                serialization += "?$encoded"
            } else {
                queryStart = null
                if (savedFragment == null) stripTrailingSpacesFromOpaquePath()
            }
            restoreAlreadyParsedFragment(savedFragment)
        }

        public fun queryPairsMut(): UrlQuery {
            val savedFragment = takeFragment()
            val currentQueryStart = queryStart
            if (currentQueryStart == null) {
                queryStart = serialization.length
                serialization += '?'
            }
            return UrlQuery(this, savedFragment)
        }

        internal fun setRawPath(pathString: String) {
            val afterPath = takeAfterPath()
            val oldAfterPathPos = serialization.length
            serialization = serialization.substring(0, pathStart) + pathString
            restoreAfterPath(oldAfterPathPos, afterPath)
        }

        public fun setPath(path: String) {
            val cleaned = path.filter { !asciiTabOrNewLine(it) }
            val cbabs = cannotBeABase()
            val pathString =
                if (cbabs) {
                    val encoded = PercentEncoding.utf8PercentEncode(cleaned, PercentEncoding::shouldEncodeControls)
                    if (encoded.startsWith("/")) "%2F${encoded.substring(1)}" else encoded
                } else if (cleaned.isEmpty() && !isSpecial() && hasHost()) {
                    ""
                } else {
                    normalizeAndEncodePath(cleaned, isSpecial())
                }
            setRawPath(pathString)
        }

        public fun pathSegmentsMut(): ParseResult<PathSegmentsMut> {
            if (cannotBeABase()) return ParseResult.failure(ParseError.NotSupported("cannot be a base"))
            return ParseResult.success(PathSegmentsMut(this))
        }

        public fun setPort(port: Int?): ParseResult<Unit> {
            if (!hasHost() || host() == Host.Domain("") || scheme() == "file") {
                return ParseResult.failure(ParseError.NotSupported("setPort"))
            }
            if (port != null && port !in 0..65535) {
                return ParseResult.failure(ParseError.InvalidPort)
            }
            var effectivePort = port
            if (effectivePort != null && effectivePort == defaultPort(scheme())) {
                effectivePort = null
            }
            setPortInternal(effectivePort)
            return ParseResult.success(Unit)
        }

        public fun setHost(host: String?): ParseResult<Unit> {
            if (cannotBeABase()) return ParseResult.failure(ParseError.CannotSetHost)

            val schemeType = scheme()
            if (host != null) {
                if (host.isEmpty() && isSpecial() && schemeType != "file") {
                    return ParseResult.failure(ParseError.EmptyHost)
                }
                val parsed = if (isSpecial()) Host.parse(host) else Host.parseOpaque(host)
                if (parsed.isFailure) {
                    return ParseResult.failure(parsed.exceptionOrNull() ?: ParseError.InvalidDomainCharacter)
                }
                setHostInternal(parsed.getOrThrow(), null)
            } else if (hasHost()) {
                if (isSpecial() && schemeType != "file") {
                    return ParseResult.failure(ParseError.EmptyHost)
                }
                if (serialization.length == pathStart) serialization += "/"
                val newPathStart = if (schemeType == "file") schemeEnd + 3 else schemeEnd + 1
                serialization = serialization.substring(0, newPathStart) + serialization.substring(pathStart)
                val offset = pathStart - newPathStart
                pathStart = newPathStart
                usernameEnd = newPathStart
                hostStart = newPathStart
                hostEnd = newPathStart
                this.host = HostInternal.None
                port = null
                queryStart = queryStart?.let { it - offset }
                fragmentStart = fragmentStart?.let { it - offset }
            }
            return ParseResult.success(Unit)
        }

        public fun setIpHost(address: String): ParseResult<Unit> {
            if (cannotBeABase()) return ParseResult.failure(ParseError.NotSupported("setIpHost"))
            if (address.startsWith("[") || address.contains(':')) {
                val inner =
                    if (address.startsWith("[")) {
                        if (!address.endsWith("]")) return ParseResult.failure(ParseError.InvalidIpv6Address)
                        address.substring(1, address.length - 1)
                    } else {
                        address
                    }
                val parsed = parseIpv6Addr(inner)
                if (parsed.isFailure) return ParseResult.failure(ParseError.InvalidIpv6Address)
                setHostInternal(Host.Ipv6(parsed.getOrThrow()), null)
            } else {
                val parsedV4 = parseIpv4Addr(address) ?: return ParseResult.failure(ParseError.InvalidIpv4Address)
                setHostInternal(Host.Ipv4(parsedV4), null)
            }
            return ParseResult.success(Unit)
        }

        public fun setPassword(password: String?): ParseResult<Unit> {
            if (!hasHost() || host() == Host.Domain("") || scheme() == "file") {
                return ParseResult.failure(ParseError.NotSupported("setPassword"))
            }
            val pwd = password.orEmpty()
            if (pwd.isNotEmpty()) {
                val encodedPwd = PercentEncoding.utf8PercentEncode(pwd, PercentEncoding::shouldEncodeUserInfo)
                val oldLen = serialization.length
                val hostAndAfter = serialization.substring(hostStart)
                serialization = serialization.substring(0, usernameEnd) + ":$encodedPwd@$hostAndAfter"
                val delta = serialization.length - oldLen
                hostStart += delta
                hostEnd += delta
                pathStart += delta
                queryStart = queryStart?.let { it + delta }
                fragmentStart = fragmentStart?.let { it + delta }
            } else if (usernameEnd < serialization.length && serialization[usernameEnd] == ':') {
                val start = usernameEnd
                val end = if (schemeEnd + 3 == usernameEnd) hostStart else hostStart - 1
                serialization = serialization.substring(0, start) + serialization.substring(end)
                val offset = end - start
                hostStart -= offset
                hostEnd -= offset
                pathStart -= offset
                queryStart = queryStart?.let { it - offset }
                fragmentStart = fragmentStart?.let { it - offset }
            }
            return ParseResult.success(Unit)
        }

        public fun setUsername(username: String): ParseResult<Unit> {
            if (!hasHost() || host() == Host.Domain("") || scheme() == "file") {
                return ParseResult.failure(ParseError.NotSupported("setUsername"))
            }
            val encodedUser = PercentEncoding.utf8PercentEncode(username, PercentEncoding::shouldEncodeUserInfo)
            val usernameStart = schemeEnd + 3
            val afterUsername = serialization.substring(usernameEnd)
            val oldLen = serialization.length
            serialization = serialization.substring(0, usernameStart) + encodedUser
            val newUsernameEmpty = serialization.length == usernameStart
            serialization +=
                when {
                    newUsernameEmpty && afterUsername.startsWith("@") -> afterUsername.substring(1)
                    !newUsernameEmpty && !afterUsername.startsWith("@") && !afterUsername.startsWith(":") -> "@$afterUsername"
                    else -> afterUsername
                }
            val delta = serialization.length - oldLen
            usernameEnd = usernameStart + encodedUser.length
            hostStart += delta
            hostEnd += delta
            pathStart += delta
            queryStart = queryStart?.let { it + delta }
            fragmentStart = fragmentStart?.let { it + delta }
            return ParseResult.success(Unit)
        }

        public fun setScheme(scheme: String): ParseResult<Unit> {
            if (scheme.isEmpty() || !asciiAlpha(scheme.first())) {
                return ParseResult.failure(ParseError.NotSupported("setScheme"))
            }
            for (c in scheme) {
                val valid = asciiAlpha(c) || c in '0'..'9' || c == '+' || c == '-' || c == '.'
                if (!valid) return ParseResult.failure(ParseError.NotSupported("setScheme"))
            }
            val newScheme = scheme.lowercase()
            val oldScheme = scheme()
            if (newScheme == "file" || oldScheme == "file") {
                return ParseResult.failure(ParseError.NotSupported("setScheme"))
            }
            val newIsSpecial = newScheme in specialSchemes
            val oldIsSpecial = oldScheme in specialSchemes
            if (newIsSpecial != oldIsSpecial) return ParseResult.failure(ParseError.NotSupported("setScheme"))
            if (newIsSpecial && !hasHost()) return ParseResult.failure(ParseError.NotSupported("setScheme"))
            val oldSchemeEnd = schemeEnd
            val delta = newScheme.length - oldSchemeEnd
            schemeEnd = newScheme.length
            serialization = newScheme + serialization.substring(oldSchemeEnd)
            usernameEnd += delta
            hostStart += delta
            hostEnd += delta
            pathStart += delta
            queryStart = queryStart?.let { it + delta }
            fragmentStart = fragmentStart?.let { it + delta }
            val currentPort = port
            if (currentPort != null && currentPort == defaultPort(newScheme)) {
                setPortInternal(null)
            }
            return ParseResult.success(Unit)
        }

        // --- Internal helpers ---

        @PublishedApi internal fun stripTrailingSpacesFromOpaquePath() {
            if (!cannotBeABase()) return
            if (fragmentStart != null) return
            if (queryStart != null) return
            while (serialization.endsWith(" ")) {
                serialization = serialization.substring(0, serialization.length - 1)
            }
        }

        @PublishedApi internal fun takeFragment(): String? {
            val frag =
                fragmentStart?.let {
                    val f = serialization.substring(it + 1)
                    serialization = serialization.substring(0, it)
                    fragmentStart = null
                    f
                }
            return frag
        }

        @PublishedApi internal fun restoreAlreadyParsedFragment(fragment: String?) {
            if (fragment != null) {
                fragmentStart = serialization.length
                serialization += "#$fragment"
            }
        }

        @PublishedApi internal fun takeAfterPath(): String =
            when {
                queryStart != null -> {
                    val after = serialization.substring(queryStart!!)
                    serialization = serialization.substring(0, queryStart!!)
                    after
                }

                fragmentStart != null -> {
                    val after = serialization.substring(fragmentStart!!)
                    serialization = serialization.substring(0, fragmentStart!!)
                    after
                }

                else -> {
                    ""
                }
            }

        @PublishedApi internal fun restoreAfterPath(oldAfterPathPosition: Int, afterPath: String) {
            fun adjust(index: Int): Int = index - oldAfterPathPosition + serialization.length
            queryStart = queryStart?.let { adjust(it) }
            fragmentStart = fragmentStart?.let { adjust(it) }
            serialization += afterPath
        }

        @PublishedApi internal fun setPortInternal(newPort: Int?) {
            when {
                port == null && newPort == null -> {}

                port != null && newPort == null -> {
                    serialization = serialization.substring(0, hostEnd) + serialization.substring(pathStart)
                    val offset = pathStart - hostEnd
                    pathStart = hostEnd
                    queryStart = queryStart?.let { it - offset }
                    fragmentStart = fragmentStart?.let { it - offset }
                }

                port != null && port == newPort -> {}

                else -> {
                    val pathAndAfter = serialization.substring(pathStart)
                    serialization = serialization.substring(0, hostEnd) + ":$newPort"
                    val oldPathStart = pathStart
                    pathStart = serialization.length

                    fun adjust(index: Int): Int = index - oldPathStart + pathStart
                    queryStart = queryStart?.let { adjust(it) }
                    fragmentStart = fragmentStart?.let { adjust(it) }
                    serialization += pathAndAfter
                }
            }
            port = newPort
        }

        @PublishedApi internal fun setHostInternal(host: Host<String>, optNewPort: Int?) {
            val oldSuffixPos = if (optNewPort != null) pathStart else hostEnd
            val suffix = serialization.substring(oldSuffixPos)
            serialization = serialization.substring(0, hostStart)
            if (!hasAuthority()) {
                serialization += "//"
                usernameEnd += 2
                hostStart += 2
            }
            serialization +=
                when (host) {
                    is Host.Domain -> host.domain
                    else -> host.toString()
                }
            hostEnd = serialization.length
            this.host = host.toInternal()

            if (optNewPort != null) {
                port = optNewPort
                serialization += ":$optNewPort"
            }
            val newSuffixPos = serialization.length
            serialization += suffix

            fun adjust(index: Int): Int = index - oldSuffixPos + newSuffixPos
            pathStart = adjust(pathStart)
            queryStart = queryStart?.let { adjust(it) }
            fragmentStart = fragmentStart?.let { adjust(it) }
        }

        override fun toString(): String = serialization

        override fun equals(other: Any?): Boolean =
            other is Url && serialization == other.serialization

        override fun hashCode(): Int = serialization.hashCode()
    }

public data class UrlQuery(
    internal var url: Url?,
    internal var fragment: String?,
) {
    public fun appendPair(key: String, value: String): UrlQuery {
        val u = url ?: return this
        val q = u.query().orEmpty()
        u.setQuery(
            if (q.isEmpty()) {
                "${encodeFormUrlencoded(key)}=${encodeFormUrlencoded(value)}"
            } else {
                "$q&${encodeFormUrlencoded(key)}=${encodeFormUrlencoded(value)}"
            },
        )
        return this
    }

    public fun extendPairs(pairs: Iterable<Pair<String, String>>): UrlQuery {
        for ((key, value) in pairs) appendPair(key, value)
        return this
    }

    public fun clear(): UrlQuery {
        url?.setQuery("")
        return this
    }

    public fun finish(): Url? {
        val u = url
        if (u != null) {
            u.restoreAlreadyParsedFragment(fragment)
        }
        url = null
        return u
    }
}

// --- Internal constants ---

internal val specialSchemes =
    setOf(
        "ftp",
        "file",
        "http",
        "https",
        "ws",
        "wss",
    )

private fun encodePathSegment(segment: String): String =
    buildString {
        for (c in segment) {
            when (c) {
                ' ', '"', '#', '<', '>', '?', '^', '`', '{', '}', '|', '%', '\\' -> {
                    val bytes = c.toString().encodeToByteArray()
                    for (b in bytes) {
                        append('%')
                        append((b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
                    }
                }

                in '\u0000'..'\u001F', in '\u007F'..'\u009F' -> {
                    val bytes = c.toString().encodeToByteArray()
                    for (b in bytes) {
                        append('%')
                        append((b.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
                    }
                }

                else -> {
                    append(c)
                }
            }
        }
    }

private fun decodePercent(s: String): String? {
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < s.length) {
        if (s[i] == '%') {
            if (i + 2 >= s.length) return null
            val hex = s.substring(i + 1, i + 3)
            val byteVal = hex.toIntOrNull(16) ?: return null
            bytes.add(byteVal.toByte())
            i += 3
        } else {
            val charBytes = s[i].toString().encodeToByteArray()
            for (b in charBytes) bytes.add(b)
            i++
        }
    }
    val byteArray = ByteArray(bytes.size) { bytes[it] }
    return try {
        byteArray.decodeToString()
    } catch (_: Exception) {
        null
    }
}

private fun normalizeAndEncodePath(path: String, special: Boolean): String {
    val withSlashes = if (special) path.replace('\\', '/') else path
    val trimmed = withSlashes.trimStart('/')
    if (trimmed.isEmpty()) return "/"
    val rawSegments = trimmed.split('/')
    val stack = ArrayList<String>(rawSegments.size)
    var endsWithDotSegment = false
    for (idx in rawSegments.indices) {
        val seg = rawSegments[idx]
        val isLast = idx == rawSegments.lastIndex
        val lower = seg.lowercase()
        when {
            lower == "." || lower == "%2e" -> {
                if (isLast) endsWithDotSegment = true
            }
            lower == ".." || lower == ".%2e" || lower == "%2e." || lower == "%2e%2e" -> {
                if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                if (isLast) endsWithDotSegment = true
            }
            else -> {
                stack.add(PercentEncoding.utf8PercentEncode(seg, PercentEncoding::shouldEncodePath))
            }
        }
    }
    if (endsWithDotSegment) {
        stack.add("")
    }
    return "/" + stack.joinToString("/")
}

internal fun pathToFileUrl(path: String): ParseResult<Url> {
    if (path.startsWith("\\\\.\\") || path.startsWith("//./")) {
        return ParseResult.failure(ParseError.NotSupported("local device path"))
    }
    val effectivePath =
        when {
            path.startsWith("\\\\?\\UNC\\") || path.startsWith("\\\\?\\unc\\") -> {
                "\\\\" + path.substring(8)
            }
            path.startsWith("//?/UNC/") || path.startsWith("//?/unc/") -> {
                "//" + path.substring(8)
            }
            path.startsWith("\\\\?\\") || path.startsWith("//?/") -> {
                path.substring(4)
            }
            else -> {
                path
            }
        }

    val isWindowsDrive =
        effectivePath.length >= 2 &&
            asciiAlpha(effectivePath[0]) &&
            (effectivePath[1] == ':' && (effectivePath.length == 2 || effectivePath[2] == '/' || effectivePath[2] == '\\'))
    val isUnc = effectivePath.startsWith("\\\\") || effectivePath.startsWith("//")

    val normalizedPath = effectivePath.replace('\\', '/')
    if (!normalizedPath.startsWith("/") && !isWindowsDrive && !isUnc) {
        return ParseResult.failure(ParseError.NotSupported("relative path"))
    }

    if (isUnc) {
        val trimmed = normalizedPath.trimStart('/')
        val slashIdx = trimmed.indexOf('/')
        val server = if (slashIdx >= 0) trimmed.substring(0, slashIdx) else trimmed
        val rest = if (slashIdx >= 0) trimmed.substring(slashIdx) else "/"
        if (server.isEmpty()) return ParseResult.failure(ParseError.EmptyHost)
        val parsedHost = Host.parse(server).getOrNull() ?: return ParseResult.failure(ParseError.InvalidDomainCharacter)
        val hostStr = parsedHost.toString()
        val rawSegments = rest.split('/').filter { it.isNotEmpty() }
        val encodedSegments = rawSegments.map { encodePathSegment(it) }
        val pathStr = "/" + encodedSegments.joinToString("/")
        val serialization = "file://$hostStr$pathStr"
        val schemeEnd = 4
        val usernameEnd = 7
        val hostStart = 7
        val hostEnd = hostStart + hostStr.length
        val hostInternal = parsedHost.toInternal()
        val pathStart = hostEnd
        return ParseResult.success(
            Url(
                serialization = serialization,
                schemeEnd = schemeEnd,
                usernameEnd = usernameEnd,
                hostStart = hostStart,
                hostEnd = hostEnd,
                host = hostInternal,
                port = null,
                pathStart = pathStart,
                queryStart = null,
                fragmentStart = null,
            ),
        )
    }

    if (isWindowsDrive) {
        val drive = normalizedPath.substring(0, 2)
        val rest = if (normalizedPath.length > 2) normalizedPath.substring(2) else ""
        val rawSegments = rest.split('/').filter { it.isNotEmpty() }
        val encodedSegments = rawSegments.map { encodePathSegment(it) }
        val pathStr = if (encodedSegments.isEmpty()) "/$drive" else "/$drive/" + encodedSegments.joinToString("/")
        val serialization = "file://$pathStr"
        return Url.parse(serialization)
    }

    val rawSegments = normalizedPath.split('/').filter { it.isNotEmpty() }
    val encodedSegments = rawSegments.map { encodePathSegment(it) }
    val pathStr = if (encodedSegments.isEmpty()) "/" else "/" + encodedSegments.joinToString("/")
    val serialization = "file://$pathStr"
    return Url.parse(serialization)
}

internal fun fileUrlToPath(url: Url): ParseResult<String> {
    if (url.scheme() != "file") return ParseResult.failure(ParseError.NotSupported("scheme is not file"))
    val h = url.host()
    val hostOk = h == null || (h is Host.Domain && (h.domain == "localhost" || h.domain == ""))
    val isUnc = h != null && !hostOk

    val segments = url.pathSegments() ?: return ParseResult.failure(ParseError.NotSupported("no path segments"))
    val decodedSegments = mutableListOf<String>()
    for (seg in segments) {
        val dec = decodePercent(seg) ?: return ParseResult.failure(ParseError.NotSupported("invalid percent encoding"))
        if ('\u0000' in dec) return ParseResult.failure(ParseError.NotSupported("contains null byte"))
        decodedSegments.add(dec)
    }

    if (isUnc) {
        val server =
            when (h) {
                is Host.Domain -> h.domain
                is Host.Ipv4 -> h.address
                is Host.Ipv6 -> h.toString()
            }
        val joined = decodedSegments.joinToString("\\")
        return ParseResult.success("\\\\$server\\$joined")
    }

    if (decodedSegments.isNotEmpty() &&
        decodedSegments[0].length == 2 &&
        asciiAlpha(decodedSegments[0][0]) &&
        decodedSegments[0][1] == ':'
    ) {
        val drive = decodedSegments[0]
        val rest = decodedSegments.drop(1)
        return ParseResult.success(if (rest.isEmpty()) "$drive\\" else "$drive\\" + rest.joinToString("\\"))
    }

    return ParseResult.success("/" + decodedSegments.joinToString("/"))
}

internal object UrlVisitor : Visitor<Url> {
    override fun expecting(): String = "a string representing an URL"

    override fun visitStr(v: String): SerdeResult<Url> {
        val result = Url.parse(v)
        return if (result.isSuccess) {
            SerdeResult.success(result.getOrThrow())
        } else {
            val err = result.exceptionOrNull()
            val desc = if (err is ParseError) err.details else (err?.message ?: "parse failed")
            SerdeResult.failure(SerdeError.custom("$desc: \"$v\""))
        }
    }
}
