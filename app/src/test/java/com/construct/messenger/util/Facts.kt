package com.construct.messenger.util

import uniffi.construct_core.EnvelopeFacts

/** What an envelope said: nothing, but for what a test is about. */
internal fun facts(sentAt: Long = 0, orderKey: String = "", ownCopy: Boolean = false, account: String = "") =
    EnvelopeFacts(accountId = account, sentAt = sentAt, orderKey = orderKey, ownCopy = ownCopy)
