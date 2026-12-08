// port-lint: source path_segments.rs
package io.github.kotlinmania.url

/**
 * Exposes methods to manipulate the path of an URL that is not cannot-be-base.
 *
 * The path always starts with a `/` slash, and is made of slash-separated segments.
 * There is always at least one segment (which may be the empty string).
 */
public class PathSegmentsMut(
    private val url: Url,
) {
    /**
     * Remove all segments in the path, leaving the minimal `url.path() == "/"`.
     *
     * Returns this instance so that method calls can be chained.
     */
    public fun clear(): PathSegmentsMut {
        url.setRawPath("/")
        return this
    }

    /**
     * Push the given segment onto the end of the path.
     */
    public fun push(segment: String): PathSegmentsMut {
        if (segment == ".") return this
        if (segment == "..") return pop()
        val encodedSegment =
            PercentEncoding.utf8PercentEncode(
                segment,
                if (url.isSpecial()) {
                    PercentEncoding::shouldEncodeSpecialPathSegment
                } else {
                    PercentEncoding::shouldEncodePathSegment
                },
            )
        val currentPath = url.path()
        val newPath =
            when {
                currentPath.isEmpty() || currentPath == "/" -> "/$encodedSegment"
                else -> "$currentPath/$encodedSegment"
            }
        url.setRawPath(newPath)
        return this
    }

    /**
     * Remove the last segment of the path.
     */
    public fun pop(): PathSegmentsMut {
        val currentPath = url.path()
        val lastSlash = currentPath.lastIndexOf('/')
        val newPath = if (lastSlash > 0) currentPath.substring(0, lastSlash) else "/"
        url.setRawPath(newPath)
        return this
    }

    /**
     * Return all current path segments as a list.
     */
    public fun segments(): List<String> = url.pathSegments().orEmpty()

    /**
     * Remove the last segment of the path if it is empty.
     */
    public fun popIfEmpty(): PathSegmentsMut {
        val currentPath = url.path()
        if (currentPath.endsWith("/") && currentPath.length > 1) {
            url.setRawPath(currentPath.removeSuffix("/"))
        }
        return this
    }

    /**
     * Append all segments in the given iterable onto the end of the path.
     */
    public fun extend(segments: Iterable<String>): PathSegmentsMut {
        for (segment in segments) {
            when (segment) {
                "." -> continue
                ".." -> pop()
                else -> push(segment)
            }
        }
        return this
    }

    /**
     * Append all segments in the given list onto the end of the path.
     */
    public fun extend(segments: List<String>): PathSegmentsMut =
        extend(segments.asIterable())

    /**
     * Restores after-path position and state on drop.
     */
    public fun drop() {
    }

    public companion object {
        public fun new(url: Url): PathSegmentsMut = PathSegmentsMut(url)
    }
}
