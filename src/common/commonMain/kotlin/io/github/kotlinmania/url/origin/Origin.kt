// port-lint: source origin.rs
package io.github.kotlinmania.url.origin

import io.github.kotlinmania.idna.domainToUnicode
import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.clone.clone
import io.github.kotlinmania.rustlang.core.result.Result
import io.github.kotlinmania.rustlang.core.sync.atomic.AtomicUsize
import io.github.kotlinmania.rustlang.core.sync.atomic.Ordering
import io.github.kotlinmania.rustlang.core.sync.atomic.fetchAdd
import io.github.kotlinmania.rustlang.core.sync.atomic.new
import io.github.kotlinmania.url.Url
import io.github.kotlinmania.url.host.Host
import io.github.kotlinmania.url.host.toOwned
import io.github.kotlinmania.url.parser.defaultPort

public fun urlOrigin(url: Url): Origin {
    val scheme = url.scheme()
    return when (scheme) {
        "blob" -> {
            val result = Url.parse(url.path().asStr())
            when (result) { is Result.Ok -> {
                val url1 = result.okValue()
                urlOrigin(url1)
            }; is Result.Err -> {
                Origin.newOpaque()
            } }
        }
        "ftp", "http", "https", "ws", "wss" -> Origin.Tuple(RustAllocString.from(scheme), url.host()!!.toOwned(), url.portOrKnownDefault()!!)
        // Note: Figure out what to do if the scheme is a file
        "file" -> Origin.newOpaque()
        else -> Origin.newOpaque()
    }
}

/**
 * The origin of an URL
 *
 * Two URLs with the same origin are considered
 * to originate from the same entity and can therefore trust
 * each other.
 *
 * The origin is determined based on the scheme as follows:
 *
 * - If the scheme is "blob" the origin is the origin of the
 *   URL contained in the path component. If parsing fails,
 *   it is an opaque origin.
 * - If the scheme is "ftp", "http", "https", "ws", or "wss",
 *   then the origin is a tuple of the scheme, host, and port.
 * - If the scheme is anything else, the origin is opaque, meaning
 *   the URL does not have the same origin as any other URL.
 *
 * For more information see <https://url.spec.whatwg.org/#origin>
 */
public sealed class Origin {
    /**
     * A globally unique identifier
     */
    public data class Opaque(public var value: OpaqueOrigin) : Origin()
    /**
     * Consists of the URL's scheme, host and port
     */
    public class Tuple internal constructor(public var field0: RustAllocString, field1CtorArg: Host<RustAllocString>, public var field2: UShort) : Origin() {
        public var field1: Host<RustAllocString> = field1CtorArg
            internal set

        public operator fun component1(): RustAllocString = this.field0

        public operator fun component2(): Host<RustAllocString> = this.field1

        public operator fun component3(): UShort = this.field2

        public fun copy(field0: RustAllocString = this.field0, field1: Host<RustAllocString> = this.field1, field2: UShort = this.field2): Tuple = Tuple(field0 = field0, field1CtorArg = field1, field2 = field2)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Tuple) return false
            if (this.field0 != other.field0) return false
            if (this.field1 != other.field1) return false
            if (this.field2 != other.field2) return false
            return true
        }

        override fun hashCode(): Int {
            var result = this.field0.hashCode()
            result = 31 * result + this.field1.hashCode()
            result = 31 * result + this.field2.hashCode()
            return result
        }

        public companion object {
            public operator fun invoke(
                field0: RustAllocString,
                field1: Host<RustAllocString>,
                field2: UShort,
            ): Tuple = Tuple(
                field0 = field0,
                field1CtorArg = field1,
                field2 = field2,
            )
        }
    }

    public fun rustEquals(other: Origin): Boolean = this == other

    /**
     * Return whether this origin is a (scheme, host, port) tuple
     * (as opposed to an opaque origin).
     */
    public open fun isTuple(): Boolean =
        when (this) {
            is Origin.Tuple -> true
            else -> false
        }

    /**
     * <https://html.spec.whatwg.org/multipage/#ascii-serialisation-of-an-origin>
     */
    public open fun asciiSerialization(): RustAllocString =
        when (this) {
            is Origin.Opaque -> RustAllocString.from("null")
            is Origin.Tuple -> {
                val (scheme, host, port) = this
                if (defaultPort(scheme) == port) {
                    RustAllocString.from("$scheme://$host")
                } else {
                    RustAllocString.from("$scheme://$host:$port")
                }
            }
        }

    /**
     * <https://html.spec.whatwg.org/multipage/#unicode-serialisation-of-an-origin>
     */
    public open fun unicodeSerialization(): RustAllocString =
        when (this) {
            is Origin.Opaque -> RustAllocString.from("null")
            is Origin.Tuple -> {
                val (scheme, host, port) = this
                val host1 =
                    when (host) {
                        is Host.Domain -> {
                            val (domain) = host
                            val (domain1, errors) = domainToUnicode(domain)
                            Host.Domain(domain1)
                        }
                        else -> host.clone()
                    }
                if (defaultPort(scheme) == port) {
                    RustAllocString.from("$scheme://$host1")
                } else {
                    RustAllocString.from("$scheme://$host1:$port")
                }
            }
        }

    public companion object {
        /**
         * Creates a new opaque origin that is only equal to itself.
         */
        public fun newOpaque(): Origin {
            val COUNTER: AtomicUsize = AtomicUsize.new(0)
            return Origin.Opaque(OpaqueOrigin(COUNTER.fetchAdd(1, Ordering.SeqCst)))
        }
    }
}

/**
 * Opaque identifier for URLs that have file or other schemes
 */
public open class OpaqueOrigin(
    public var value: Int,
) {
    public var field0: Int
        get() = value
        set(v) {
            value = v
        }

    public open fun clone(): OpaqueOrigin = OpaqueOrigin(value)

    public companion object
}
