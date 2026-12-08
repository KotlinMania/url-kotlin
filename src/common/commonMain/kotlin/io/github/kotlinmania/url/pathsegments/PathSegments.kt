// port-lint: source path_segments.rs
package io.github.kotlinmania.url.pathsegments

import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.mem.AddressableLocal
import io.github.kotlinmania.rustlang.core.mem.PrimitiveLayouts
import io.github.kotlinmania.rustlang.core.mem.RustMutableReference
import io.github.kotlinmania.rustlang.core.mem.get
import io.github.kotlinmania.rustlang.core.ptr.mutptr.asRef
import io.github.kotlinmania.rustlang.core.ptr.mutptr.len
import io.github.kotlinmania.rustlang.core.slice.asMutPtr
import io.github.kotlinmania.rustlang.core.slice.len
import io.github.kotlinmania.rustlang.core.str.len
import io.github.kotlinmania.url.Url
import io.github.kotlinmania.url.parser.Context
import io.github.kotlinmania.url.parser.Input
import io.github.kotlinmania.url.parser.SchemeType
import io.github.kotlinmania.url.parser.toU32

/**
 * Exposes methods to manipulate the path of an URL that is not cannot-be-base.
 *
 * The path always starts with a `/` slash, and is made of slash-separated segments.
 * There is always at least one segment (which may be the empty string).
 *
 * Examples:
 *
 * ```kotlin
 * import io.github.kotlinmania.rustlang.core.result.Result
 * import url.Url
 *
 * var url = when (val tryResult = Url.parse("mailto:me@example.com")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
 * check(url.pathSegmentsMut().isErr())
 * var url1 = when (val tryResult = Url.parse("http://example.net/foo/index.html")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
 * when (val tryResult = url1.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.pop().push("img").push("2/100%.png")
 * check(url1 == "http://example.net/foo/img/2%2F100%25.png")
 * return Result.Ok(Unit)
 * ```
 */
public open class PathSegmentsMut(
    public var url: Url,
    public var afterFirstSlash: Int,
    public var afterPath: RustAllocString,
    public var oldAfterPathPosition: UInt,
) : AutoCloseable {
    override fun close() {
        this.drop()
    }

    public open fun drop() {
        this.url.restoreAfterPath(this.oldAfterPathPosition, this.afterPath)
    }

    /**
     * Remove all segments in the path, leaving the minimal `url.path() == "/"`.
     *
     * Returns `Self` so that method calls can be chained.
     *
     * Example:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import url.Url
     *
     * var url = when (val tryResult = Url.parse("https://github.com/servo/rust-url/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.clear().push("logout")
     * check(url == "https://github.com/logout")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun clear(): PathSegmentsMut {
        this.url.serialization.truncate(this.afterFirstSlash)
        return this
    }

    /**
     * Remove the last segment of this URL’s path if it is empty,
     * except if these was only one segment to begin with.
     *
     * In other words, remove one path trailing slash, if any,
     * unless it is also the initial slash (so this does nothing if `url.path() == "/")`.
     *
     * Returns `Self` so that method calls can be chained.
     *
     * Example:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import url.Url
     *
     * var url = when (val tryResult = Url.parse("https://github.com/servo/rust-url/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.push("pulls")
     * check(url == "https://github.com/servo/rust-url//pulls")
     * var url1 = when (val tryResult = Url.parse("https://github.com/servo/rust-url/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url1.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.popIfEmpty().push("pulls")
     * check(url1 == "https://github.com/servo/rust-url/pulls")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun popIfEmpty(): PathSegmentsMut {
        if (this.afterFirstSlash >= this.url.serialization.len()) {
            return this
        }
        if (this.url.serialization[this.afterFirstSlash until this.url.serialization.size].asStr().endsWith('/')) {
            this.url.serialization.pop()
        }
        return this
    }

    /**
     * Remove the last segment of this URL’s path.
     *
     * If the path only has one segment, make it empty such that `url.path() == "/"`.
     *
     * Returns `Self` so that method calls can be chained.
     */
    public open fun pop(): PathSegmentsMut {
        if (this.afterFirstSlash >= this.url.serialization.len()) {
            return this
        }
        val lastSlash = this.url.serialization[this.afterFirstSlash until this.url.serialization.size].rfind('/').unwrapOr(0)
        this.url.serialization.truncate(this.afterFirstSlash + lastSlash)
        return this
    }

    /**
     * Append the given segment at the end of this URL’s path.
     *
     * See the documentation for `.extend()`.
     *
     * Returns `Self` so that method calls can be chained.
     */
    public open fun push(segment: String): PathSegmentsMut = this.extend(segment)

    /**
     * Append each segment from the given iterator at the end of this URL’s path.
     *
     * Each segment is percent-encoded like in `Url.parse` or `Url.join`,
     * except that `%` and `/` characters are also encoded (to `% 25` and `% 2F`).
     * This is unlike `Url.parse` where `%` is left as-is in case some of the input
     * is already percent-encoded, and `/` denotes a path segment separator.)
     *
     * Note that, in addition to slashes between new segments,
     * this always adds a slash between the existing path and the new segments
     * *except* if the existing path is `"/"`.
     * If the previous last segment was empty (if the path had a trailing slash)
     * the path after `.extend()` will contain two consecutive slashes.
     * If that is undesired, call `.popIfEmpty()` first.
     *
     * To obtain a behavior similar to `Url.join`, call `.pop()` unconditionally first.
     *
     * Returns `Self` so that method calls can be chained.
     *
     * Example:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import url.Url
     *
     * var url = when (val tryResult = Url.parse("https://github.com/")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * val org = "servo"
     * val repo = "rust-url"
     * val issueNumber = "188"
     * when (val tryResult = url.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.extend(listOf(org, repo, "issues", issueNumber))
     * check(url == "https://github.com/servo/rust-url/issues/188")
     * return Result.Ok(Unit)
     * ```
     *
     * In order to make sure that parsing the serialization of an URL gives the same URL,
     * a segment is ignored if it is `"."` or `".."`:
     *
     * ```kotlin
     * import io.github.kotlinmania.rustlang.core.result.Result
     * import url.Url
     *
     * var url = when (val tryResult = Url.parse("https://github.com/servo")) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }
     * when (val tryResult = url.pathSegmentsMut().mapErr({ "cannot be base" })) { is Result.Ok -> tryResult.okValue(); is Result.Err -> return Result.Err(tryResult.errValue()) }.extend(listOf("..", "rust-url", ".", "pulls"))
     * check(url == "https://github.com/servo/rust-url/pulls")
     * return Result.Ok(Unit)
     * ```
     */
    public open fun <I> extend(segments: I): PathSegmentsMut {
        val schemeType = SchemeType.from(this.url.scheme())
        val pathStart = this.url.pathStart.toInt()
        this.url.mutate({ parser ->
            parser.context = Context.PathSegmentSetter
            for (segment in segments) {
                val segment1 = segment.asRef()
                if (when (segment1) {
                    ".", ".." -> true
                    else -> false
                }) {
                    continue
                }
                if (parser.serialization.len() > pathStart + 1 || parser.serialization.len() == pathStart) {
                    parser.serialization.push('/')
                }
                val localStorageL256C16 = AddressableLocal(true, PrimitiveLayouts.BOOL)
                // Note account for this?
                parser.parsePath(schemeType, RustMutableReference(localStorageL256C16.asMutPtr(), localStorageL256C16.layout), pathStart, Input.newNoTrim(segment1))
            }
        })
        return this
    }

    public companion object
}

// Not re-exported outside the crate
public fun new(url: Url): PathSegmentsMut {
    val afterPath = url.takeAfterPath()
    val oldAfterPathPosition = toU32(url.serialization.len()).unwrap()
    // Special urls always have a non empty path
    if (SchemeType.from(url.scheme()).isSpecial()) {
        check(url.byteAt(url.pathStart) == 47u.toUByte())
    } else {
        check(url.serialization.len() == url.pathStart.toInt() || url.byteAt(url.pathStart) == 47u.toUByte())
    }
    return PathSegmentsMut(afterFirstSlash = url.pathStart.toInt() + ("/").length, url = url, oldAfterPathPosition = oldAfterPathPosition, afterPath = afterPath)
}
