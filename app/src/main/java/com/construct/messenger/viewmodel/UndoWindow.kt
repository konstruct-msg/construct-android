package com.construct.messenger.viewmodel

/**
 * The window after committing to what erases this device — deleting the identity, signing out —
 * in which the same button aborts. A tap starts it; it running out does the thing. Its state,
 * apart from any clock, so what a tick and an abort do is testable.
 *
 * **Canon:** iOS `UndoWindow` (UndoWindowConfirmationView.swift), vault todo 375.
 */
class UndoWindow {
    sealed interface Phase {
        data object Idle : Phase
        data class Pending(val secondsLeft: Int) : Phase
        data object Done : Phase
    }

    var phase: Phase = Phase.Idle
        private set

    val secondsLeft: Int? get() = (phase as? Phase.Pending)?.secondsLeft

    fun start(seconds: Int) {
        if (phase != Phase.Idle) return
        phase = if (seconds > 0) Phase.Pending(seconds) else Phase.Done
    }

    /** One second passed. True when this tick ends the window: the action is due, once. */
    fun tick(): Boolean {
        val left = (phase as? Phase.Pending)?.secondsLeft ?: return false
        if (left > 1) {
            phase = Phase.Pending(left - 1)
            return false
        }
        phase = Phase.Done
        return true
    }

    /** Back to the start; nothing happens. A window that already ran out stays done. */
    fun abort() {
        if (phase is Phase.Pending) phase = Phase.Idle
    }

    companion object {
        /** iOS `UndoWindowSheetLayout.windowSeconds`. */
        const val SECONDS = 10
    }
}
