package io.github.kotlinmania.url

import io.github.kotlinmania.percentencoding.percentDecode
import io.github.kotlinmania.percentencoding.percentDecodeStr
import io.github.kotlinmania.percentencoding.percentEncode
import io.github.kotlinmania.rustlang.alloc.ffi.cstr.toStringLossy
import io.github.kotlinmania.rustlang.alloc.io.util.Split
import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.alloc.string.fromUtf8String
import io.github.kotlinmania.rustlang.alloc.vec.Vec
import io.github.kotlinmania.rustlang.alloc.vec.new
import io.github.kotlinmania.rustlang.core.char.methods.isAsciiAlphabetic
import io.github.kotlinmania.rustlang.core.mem.get
import io.github.kotlinmania.rustlang.core.ops.range.Range
import io.github.kotlinmania.rustlang.core.ops.range.RangeFrom
import io.github.kotlinmania.rustlang.core.ops.range.RangeTo
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.rustlang.core.slice.len
import io.github.kotlinmania.rustlang.core.str.len
import io.github.kotlinmania.rustlang.std.ffi.OsStr
import io.github.kotlinmania.rustlang.std.os.unix.prelude.OsStrExt
import io.github.kotlinmania.rustlang.std.path.Component
import io.github.kotlinmania.rustlang.std.path.Path
import io.github.kotlinmania.rustlang.std.path.PathBuf
import io.github.kotlinmania.rustlang.std.path.Prefix
import io.github.kotlinmania.url.host.Host
import io.github.kotlinmania.url.host.HostInternal
import io.github.kotlinmania.url.host.parseCow
import io.github.kotlinmania.url.parser.PATH_SEGMENT
import io.github.kotlinmania.url.parser.SPECIAL_PATH_SEGMENT
import io.github.kotlinmania.url.parser.asciiAlpha
import io.github.kotlinmania.url.parser.isWindowsDriveLetter
import io.github.kotlinmania.url.parser.toU32

internal fun pathToFileUrlSegments(path: Path, serialization: RustAllocString): Result<Pair<UInt, HostInternal>, Unit> {
    if (!path.isAbsolute()) {
        return Result.Err<Pair<UInt, HostInternal>, Unit>(Unit)
    }
    val hostEnd = toU32(serialization.len()).unwrap()
    var empty = true
    // skip the root component
    for (component in path.components().skip(1)) {
        empty = false
        serialization.push('/')
        serialization.extend(percentEncode(component.asOsStr().toStringLossy().encodeToByteArray().map { it.toUByte() }, SPECIAL_PATH_SEGMENT))
    }
    if (empty) {
        // An URL’s path must not be empty.
        serialization.push('/')
    }
    return Result.Ok<Pair<UInt, HostInternal>, Unit>(Pair(hostEnd, HostInternal.None))
}

// Build this unconditionally to alleviate https://github.com/servo/rust-url/issues/102
internal fun pathToFileUrlSegmentsWindows(path: Path, serialization: RustAllocString): Result<Pair<UInt, HostInternal>, Unit> {
    if (!path.isAbsolute()) {
        return Result.Err<Pair<UInt, HostInternal>, Unit>(Unit)
    }
    val components = path.components()
    val hostStart = serialization.len() + 1
    lateinit var hostEnd: T
    lateinit var hostInternal: HostInternal
    when (val matchVal = components.next()) {
        is Component.Prefix -> {
            val (p) = matchVal as Component.Prefix
            when (val matchVal1 = p.kind()) {
                is Prefix.Disk -> {
                    val (letter) = matchVal1
                    hostEnd = toU32(serialization.len()).unwrap()
                    hostInternal = HostInternal.None
                    serialization.push('/')
                    serialization.push(letter.toInt().toChar())
                    serialization.push(':')
                }
                is Prefix.VerbatimDisk -> {
                    val (letter1) = matchVal1
                    hostEnd = toU32(serialization.len()).unwrap()
                    hostInternal = HostInternal.None
                    serialization.push('/')
                    serialization.push(letter1.toInt().toChar())
                    serialization.push(':')
                }
                is Prefix.Unc -> {
                    val (server, share) = matchVal1
                    val host = when (val tryResult = Host.parseCow(when (val tryResult = server.toStr().okOr(Unit)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }.into()).mapErr({ Unit })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }
                    serialization.pushStr("$host")
                    hostEnd = toU32(serialization.len()).unwrap()
                    hostInternal = HostInternal.from(host)
                    serialization.push('/')
                    val share1 = when (val tryResult = share.toStr().okOr(Unit)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }
                    serialization.extend(percentEncode(share1.asBytes(), PATH_SEGMENT))
                }
                is Prefix.VerbatimUNC -> {
                    val (server1, share2) = matchVal1
                    val host1 = when (val tryResult = Host.parseCow(when (val tryResult = server1.toStr().okOr(Unit)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }.into()).mapErr({ Unit })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }
                    serialization.pushStr("$host1")
                    hostEnd = toU32(serialization.len()).unwrap()
                    hostInternal = HostInternal.from(host1)
                    serialization.push('/')
                    val share3 = when (val tryResult = share2.toStr().okOr(Unit)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }
                    serialization.extend(percentEncode(share3.asBytes(), PATH_SEGMENT))
                }
                else -> { return Result.Err<Pair<UInt, HostInternal>, Unit>(Unit) }
            }
        }
        else -> { return Result.Err<Pair<UInt, HostInternal>, Unit>(Unit) }
    }
    var pathOnlyHasPrefix = true
    for (component in components) {
        if (component == Component.RootDir) {
            continue
        }
        pathOnlyHasPrefix = false
        // Note: somehow work with non-unicode?
        val component1 = when (val tryResult = component.asOsStr().toStr().okOr(Unit)) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<Pair<UInt, HostInternal>, Unit>(tryResult.errValue()) }
        serialization.push('/')
        serialization.extend(percentEncode(component1.asBytes(), PATH_SEGMENT))
    }
    // A windows drive letter must end with a slash.
    if (serialization.len() > hostStart && isWindowsDriveLetter(serialization[hostStart until serialization.size]) && pathOnlyHasPrefix) {
        serialization.push('/')
    }
    return Result.Ok<Pair<UInt, HostInternal>, Unit>(Pair(hostEnd, hostInternal))
}

internal fun fileUrlSegmentsToPathbuf(estimatedCapacity: Int, host: String?, segments: Split<Char>): Result<PathBuf, Unit> {
    if (host != null) {
        return Result.Err<PathBuf, Unit>(Unit)
    }
    val bytes = Vec.new<UByte>()
    when (val tryResult = bytes.tryReserve(estimatedCapacity).mapErr({ Unit })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<PathBuf, Unit>(tryResult.errValue()) }
    if (false) {
        bytes.extend("file:".encodeToByteArray())
    }
    for (segment in segments) {
        bytes.push(47u.toUByte())
        bytes.extend(percentDecode(segment.encodeToByteArray().map { it.toUByte() }))
    }
    // A windows drive letter must end with a slash.
    if (bytes.len() > 2 && bytes.get(bytes.len() - 2).isAsciiAlphabetic() &&
        when (bytes.get(bytes.len() - 1)) {
            58u.toUByte(), 124u.toUByte() -> true
            else -> false
        }) {
        bytes.push(47u.toUByte())
    }
    val path = when (val tryResult = fromUtf8String(bytes).map({ path -> PathBuf.from(path.asStr()) }).mapErr({ Unit })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<PathBuf, Unit>(tryResult.errValue()) }
    check(path.isAbsolute()) { "to_file_path() failed to produce an absolute Path" }
    return Result.Ok<PathBuf, Unit>(path)
}

// Build this unconditionally to alleviate https://github.com/servo/rust-url/issues/102
internal fun fileUrlSegmentsToPathbufWindows(estimatedCapacity: Int, host: String?, segments: Split<Char>): Result<PathBuf, Unit> {
    val string = RustAllocString.new()
    when (val tryResult = string.tryReserve(estimatedCapacity).mapErr({ Unit })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<PathBuf, Unit>(tryResult.errValue()) }
    if (host != null) {
        val host1 = host
        string.pushStr("\\\\")
        string.pushStr(host1.asStr())
    } else {
        val first = when (val tryResult = (segments.next()?.let { Result.Ok<PathBuf, Unit>(it) } ?: Result.Err<PathBuf, Unit>(Unit))) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err<PathBuf, Unit>(tryResult.errValue()) }
        when (first.len()) {
            2 -> {
                if (!first.startsWith(::asciiAlpha) || first.asBytes()[1] != 58u.toUByte()) {
                    return Result.Err<PathBuf, Unit>(Unit)
                }
                string.pushStr(first)
            }
            4 -> {
                if (!first.startsWith(::asciiAlpha)) {
                    return Result.Err<PathBuf, Unit>(Unit)
                }
                val bytes = first.asBytes()
                if (bytes[1] != 37u.toUByte() || bytes[2] != 51u.toUByte() || (bytes[3] != 97u.toUByte() && bytes[3] != 65u.toUByte())) {
                    return Result.Err<PathBuf, Unit>(Unit)
                }
                string.pushStr(first[0 until 1])
                string.push(':')
            }
            else -> { return Result.Err<PathBuf, Unit>(Unit) }
        }
    }
    for (segment in segments) {
        string.push('\\')
        // Currently non-unicode windows paths cannot be represented
        run {
            val matchVal = percentDecodeStr(segment).decodeUtf8()
            when (matchVal) { is Result.Ok -> {
                val s = matchVal.okValue()
                string.pushStr(s)
            }; is Result.Err -> {
                return Result.Err<PathBuf, Unit>(Unit)
            } }
        }
    }
    // ensure our estimated capacity was good
    if (false) {
        check(string.len() <= estimatedCapacity) { "len: ${string.len()}, capacity: $estimatedCapacity" }
    }
    val path = PathBuf.from(string.asStr())
    check(path.isAbsolute()) { "to_file_path() failed to produce an absolute Path" }
    return Result.Ok<PathBuf, Unit>(path)
}

/**
 * String conversion.
 */
public fun fromString(value: Url): RustAllocString = value.serialization

public fun Range<UInt>.sliceOf(s: String): String = s.substring(this.start.toInt() until this.end.toInt()).asStr()

public fun RangeFrom<UInt>.sliceOf(s: String): String = s.substring(this.start.toInt()).asStr()

public fun RangeTo<UInt>.sliceOf(s: String): String = s.substring(0 until this.end.toInt()).asStr()
