package com.construct.messenger.invite

/**
 * An account's address: its Ed25519 recovery public key. The server resolves it to the account
 * (`route_id = SHA-256(0x0001 || key)`), so a message names its recipient by a key the recipient
 * chose instead of an id the server assigned.
 *
 * Where each copy comes from, and why none comes from the server:
 *  - our own: derived from the recovery phrase on this device — at setup, or when the phrase is
 *    entered to confirm it. A key the server handed us could name another account, and every
 *    contact we invite would then write to it and lose the message without a word (an unknown
 *    address is accepted and dropped by design).
 *  - a peer's: from their signed invite ([InviteObject.addr]), verified against their device.
 *
 * The rules over it (the wire form `ed25519:<hex>`, the recipient field, the own-address verdict,
 * the pin) are the core's since 0.88 (`account_address_*`); decision
 * `invite-carries-the-account-address.md`.
 */
object AccountAddress {
    /** An Ed25519 public key. */
    const val LENGTH = 32
}
