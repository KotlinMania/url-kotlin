// port-lint: tests slicing.rs
package io.github.kotlinmania.url.slicing

public class SlicingInlineTests {
    @kotlin.test.Test
    public fun testCountDigits() {
        check(countDigits(0u.toUShort()) == 1)
        check(countDigits(1u.toUShort()) == 1)
        check(countDigits(9u.toUShort()) == 1)
        check(countDigits(10u.toUShort()) == 2)
        check(countDigits(99u.toUShort()) == 2)
        check(countDigits(100u.toUShort()) == 3)
        check(countDigits(9999u.toUShort()) == 4)
        check(countDigits(65535u.toUShort()) == 5)
    }
}
