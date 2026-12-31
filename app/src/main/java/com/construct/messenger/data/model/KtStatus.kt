package com.construct.messenger.data.model

/**
 * The verdict of the last Key Transparency check of a contact's bundle. Codes are iOS `KTStatus`
 * (`User+CoreDataProperties.swift`), so a history snapshot or a log reads the same on both.
 * iOS's 2, `keyChanged`, is not written on either platform and is not used here.
 */
enum class KtStatus(val code: Int) {
    /** No proof judged yet — a new contact, or a server that sends none. */
    UNVERIFIED(0),

    /** The key server's proof for their identity key verified against a signed tree head. */
    VERIFIED(1),

    /** The proof did not verify: malformed, not in the tree, or the head's signature is bad. */
    FAILED(3),
    ;

    companion object {
        fun of(code: Int): KtStatus = entries.firstOrNull { it.code == code } ?: UNVERIFIED
    }
}

/**
 * The warning shown for a contact, whichever source raised it. **Canon:** iOS `ContactTrustAlert`.
 */
enum class ContactTrustAlert {
    /** They named an account address other than the one pinned for them. */
    ADDRESS_CHANGED,

    /** Their account has a device none of its devices we trust vouched for. */
    UNVOUCHED_DEVICE,

    /** Their account has another key, and nothing says the change was theirs. */
    ACCOUNT_KEY_REPLACED,

    /** The same, put away in the chat. */
    ACCOUNT_KEY_HIDDEN,

    /** The key server's proof for their bundle did not verify. */
    VERIFICATION_FAILED,
    ;

    /** Whether the chat says it above the messages. The badge, the list and the card always do. */
    val isInChat: Boolean get() = this != ACCOUNT_KEY_HIDDEN

    /** Whether "I've checked" puts it away. Not for the key: only the comparison does. */
    val canBeAcknowledged: Boolean get() = this != ACCOUNT_KEY_REPLACED && this != ACCOUNT_KEY_HIDDEN

    companion object {
        /** A pending event outranks a failed proof: it is the one the user has to acknowledge. */
        fun of(notice: SecurityNotice, kt: KtStatus): ContactTrustAlert? = when (notice) {
            SecurityNotice.ADDRESS_CHANGED -> ADDRESS_CHANGED
            SecurityNotice.UNVOUCHED_DEVICE -> UNVOUCHED_DEVICE
            SecurityNotice.ACCOUNT_KEY_REPLACED -> ACCOUNT_KEY_REPLACED
            SecurityNotice.ACCOUNT_KEY_HIDDEN -> ACCOUNT_KEY_HIDDEN
            SecurityNotice.NONE -> VERIFICATION_FAILED.takeIf { kt == KtStatus.FAILED }
        }
    }
}
