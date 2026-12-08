package io.github.kotlinmania.url

import io.github.kotlinmania.rustlang.alloc.string.RustAllocString
import io.github.kotlinmania.rustlang.core.net.*
import io.github.kotlinmania.rustlang.core.ops.range.Range
import io.github.kotlinmania.rustlang.core.ops.range.RangeFrom
import io.github.kotlinmania.rustlang.core.ops.range.RangeTo

/**
 * String conversion.
 */
public fun fromString(value: Url): RustAllocString = value.serialization

public fun Range<UInt>.sliceOf(s: String): String = s.substring(this.start.toInt() until this.end.toInt())

public fun RangeFrom<UInt>.sliceOf(s: String): String = s.substring(this.start.toInt())

public fun RangeTo<UInt>.sliceOf(s: String): String = s.substring(0 until this.end.toInt())
