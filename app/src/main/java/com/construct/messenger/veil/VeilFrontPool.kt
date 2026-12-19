package com.construct.messenger.veil

/**
 * The order in which the learned fronts are dialled, pure, so it is tested without a keystore or
 * the network: fewest in-session failures first, newest as the tie-break. A blocked front is tried
 * last, never dropped (add-only; the pin stays, so eviction is never censor-triggerable). The
 * failure map is the caller's, in-memory and reset on a network path change; nothing about "front
 * X is dead on network Y" is persisted (`decisions/no-client-side-network-learning.md`).
 *
 * **Canon:** iOS `RelayPool`.
 */
object VeilFrontPool {

    /** Learned fronts ordered for dialling: fewest failures first, then newest. Stable + pure. */
    fun order(fronts: List<LearnedFront>, failures: Map<String, Int>): List<LearnedFront> =
        fronts.sortedWith(
            compareBy<LearnedFront> { failures[it.address] ?: 0 }
                .thenByDescending { it.learnedAtMs },
        )
}
