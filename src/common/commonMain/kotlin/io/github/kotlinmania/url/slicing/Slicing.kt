// port-lint: source slicing.rs
package io.github.kotlinmania.url.slicing

import io.github.kotlinmania.rustlang.core.ops.range.Range
import io.github.kotlinmania.rustlang.core.ops.range.RangeFrom
import io.github.kotlinmania.rustlang.core.ops.range.RangeFull
import io.github.kotlinmania.rustlang.core.ops.range.RangeTo
import io.github.kotlinmania.url.Url

public fun Url.index(arg0: RangeFull): String = this.serialization

public fun Url.index(range: RangeFrom<Position>): String = this.serialization.substring(this.index(range.start))

public fun Url.index(range: RangeTo<Position>): String = this.serialization.substring(0 until this.index(range.end))

public fun Url.index(range: Range<Position>): String = this.serialization.substring(this.index(range.start) until this.index(range.end))

// Counts how many base-10 digits are required to represent n in the given base
internal fun countDigits(n: UShort): Int =
    when (n) {
        in 0u.toUShort()..9u.toUShort() -> { 1 }
        in 10u.toUShort()..99u.toUShort() -> { 2 }
        in 100u.toUShort()..999u.toUShort() -> { 3 }
        in 1000u.toUShort()..9999u.toUShort() -> { 4 }
        in 10000u.toUShort()..65535u.toUShort() -> 5
    }

/**
 * Indicates a position within a URL based on its components.
 *
 * A range of positions can be used for slicing `Url`:
 *
 * ```kotlin
 * val serialization: String = someUrl
 * val serializationWithoutFragment: String = someUrl[0 until Position.AfterQuery]
 * val authority: String = someUrl[Position.BeforeUsername until Position.AfterPort]
 * val dataUrlPayload: String = someUrl[Position.BeforePath until Position.AfterQuery]
 * val schemeRelative: String = someUrl[Position.BeforeUsername until someUrl.size]
 * ```
 *
 * In a pseudo-grammar (where `[`…`]?` makes a sub-sequence optional),
 * URL components and delimiters that separate them are:
 *
 * ```kotlin
 * url = scheme ":"["//"[username[":" password] "@"] host[":" port]] path["?" query]["#" fragment]
 * ```
 *
 * When a given component is not present,
 * its "before" and "after" position are the same
 * (so that `someUrl[BeforeFoo .. AfterFoo]` is the empty string)
 * and component ordering is preserved
 * (so that a missing query "is between" a path and a fragment).
 *
 * The end of a component and the start of the next are either the same or separate
 * by a delimiter.
 * (Note that the initial `/` of a path is considered part of the path here, not a delimiter.)
 * For example, `url[.. BeforeFragment]` would include a `#` delimiter (if present in `url`),
 * so `url[.. AfterQuery]` might be desired instead.
 *
 * `BeforeScheme` and `AfterFragment` are always the start and end of the entire URL,
 * so `url[BeforeScheme .. X]` is the same as `url[.. X]`
 * and `url[X .. AfterFragment]` is the same as `url[X ..]`.
 */
public sealed class Position {
    public data object BeforeScheme : Position()
    public data object AfterScheme : Position()
    public data object BeforeUsername : Position()
    public data object AfterUsername : Position()
    public data object BeforePassword : Position()
    public data object AfterPassword : Position()
    public data object BeforeHost : Position()
    public data object AfterHost : Position()
    public data object BeforePort : Position()
    public data object AfterPort : Position()
    public data object BeforePath : Position()
    public data object AfterPath : Position()
    public data object BeforeQuery : Position()
    public data object AfterQuery : Position()
    public data object BeforeFragment : Position()
    public data object AfterFragment : Position()

    private fun kmDiscriminant(): Int =
        when (this) {
        BeforeScheme -> 0
        AfterScheme -> 1
        BeforeUsername -> 2
        AfterUsername -> 3
        BeforePassword -> 4
        AfterPassword -> 5
        BeforeHost -> 6
        AfterHost -> 7
        BeforePort -> 8
        AfterPort -> 9
        BeforePath -> 10
        AfterPath -> 11
        BeforeQuery -> 12
        AfterQuery -> 13
        BeforeFragment -> 14
        AfterFragment -> 15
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

public fun Url.index(position: Position): Int =
    when (position) {
        Position.BeforeScheme -> 0
        Position.AfterScheme -> this.schemeEnd.toInt()
        Position.BeforeUsername -> {
            if (this.hasAuthority()) {
                this.schemeEnd.toInt() + ("://").length
            } else {
                check(this.byteAt(this.schemeEnd) == 58u.toUByte())
                check(this.schemeEnd + (":").length.toUInt() == this.usernameEnd)
                this.schemeEnd.toInt() + (":").length
            }
        }
        Position.AfterUsername -> this.usernameEnd.toInt()
        Position.BeforePassword -> {
            if (this.hasAuthority() && this.byteAt(this.usernameEnd) == 58u.toUByte()) {
                this.usernameEnd.toInt() + (":").length
            } else {
                check(this.usernameEnd == this.hostStart)
                this.usernameEnd.toInt()
            }
        }
        Position.AfterPassword -> {
            if (this.hasAuthority() && this.byteAt(this.usernameEnd) == 58u.toUByte()) {
                check(this.byteAt(this.hostStart - ("@").length.toUInt()) == 64u.toUByte())
                this.hostStart.toInt() - ("@").length
            } else {
                check(this.usernameEnd == this.hostStart)
                this.hostStart.toInt()
            }
        }
        Position.BeforeHost -> this.hostStart.toInt()
        Position.AfterHost -> this.hostEnd.toInt()
        Position.BeforePort -> {
            if (this.port != null) {
                check(this.byteAt(this.hostEnd) == 58u.toUByte())
                this.hostEnd.toInt() + (":").length
            } else {
                this.hostEnd.toInt()
            }
        }
        Position.AfterPort -> {
            when (val matchVal = this.port) {
                null -> {
                    this.hostEnd.toInt()
                }
                else -> {
                    val port = matchVal
                    check(this.byteAt(this.hostEnd) == 58u.toUByte())
                    this.hostEnd.toInt() + (":").length + countDigits(port)
                }
            }
        }
        Position.BeforePath -> this.pathStart.toInt()
        Position.AfterPath -> run {
            val matchVal1 = Pair(this.queryStart, this.fragmentStart)
            when {
                matchVal1.first != null -> {
                    val q = matchVal1.first!!
                    q.toInt()
                }
                matchVal1.first == null && matchVal1.second != null -> {
                    val f = matchVal1.second!!
                    f.toInt()
                }
                else -> this.serialization.length
            }
        }
        Position.BeforeQuery -> run {
            val matchVal2 = Pair(this.queryStart, this.fragmentStart)
            when {
                matchVal2.first != null -> {
                    val q1 = matchVal2.first!!
                    check(this.byteAt(q1) == 63u.toUByte())
                    q1.toInt() + ("?").length
                }
                matchVal2.first == null && matchVal2.second != null -> {
                    val f1 = matchVal2.second!!
                    f1.toInt()
                }
                else -> this.serialization.length
            }
        }
        Position.AfterQuery -> when (val matchVal3 = this.fragmentStart) {
            null -> this.serialization.length
            else -> {
                val f2 = matchVal3
                f2.toInt()
            }
        }
        Position.BeforeFragment -> when (val matchVal4 = this.fragmentStart) {
            null -> this.serialization.length
            else -> {
                val f3 = matchVal4
                check(this.byteAt(f3) == 35u.toUByte())
                f3.toInt() + ("#").length
            }
        }
        Position.AfterFragment -> this.serialization.length
    }
