package com.construct.messenger.util

import org.junit.Assert.fail

/**
 * What must hold and does not yet: passes while [block]'s assertion fails, fails the day it holds —
 * then the wrapper comes off. iOS `XCTExpectFailure`, Rust `#[should_panic]`. Only an assertion
 * counts: any other throw is a broken fixture and goes through.
 */
internal inline fun knownLoss(todo: String, block: () -> Unit) {
    try {
        block()
    } catch (expected: AssertionError) {
        println("known loss, $todo: ${expected.message}")
        return
    }
    fail("$todo no longer happens: take knownLoss off this test")
}
