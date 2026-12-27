package com.construct.messenger.history

import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.io.IOException
import uniffi.construct_core.HistoryException
import uniffi.construct_core.HistoryExportException
import uniffi.construct_core.HistoryImportException

/** Why a transfer stopped, as a person is told. The log carries the core's own name for it. */
enum class HistoryTransferFailure {
    /** Not a history file, or not all of it. */
    DAMAGED,

    /** Sealed to a key this device no longer holds, or never did. */
    STALE,
    OTHER_ACCOUNT,

    /** Neither the link QR nor a certificate vouches for the other device. */
    NOT_VERIFIED,
    DEVICE_GONE,

    /** The other device has not published the keys a transfer needs. */
    DEVICE_NOT_READY,
    THIS_DEVICE_NOT_READY,

    /** The app's own store or files: most likely the disk is full. */
    STORAGE,

    /** The place the person chose for the file does not read or write. */
    PLACE,
    NETWORK,
    UNKNOWN,
}

/** The device chosen for the history is not in the account, or its bundle lacks what a transfer needs. */
class HistoryTargetException(val failure: HistoryTransferFailure) : Exception(failure.name)

/** [sending]: a bad signature is the directory's key for the other device, not the file. */
fun historyFailureOf(e: Throwable, sending: Boolean): HistoryTransferFailure = when (e) {
    is HistoryTargetException -> e.failure
    is HistoryImportException.Protocol -> historyFailureOf(e.reason, sending)
    is HistoryExportException.Protocol -> historyFailureOf(e.reason, sending)
    is HistoryImportException.UnknownSender, is HistoryExportException.UnknownReceiver -> HistoryTransferFailure.DEVICE_GONE
    is HistoryImportException.StoreClosed, is HistoryImportException.Storage,
    is HistoryExportException.StoreClosed, is HistoryExportException.Storage,
    -> HistoryTransferFailure.STORAGE
    is HistoryException -> when (e) {
        is HistoryException.Malformed, is HistoryException.Truncated, is HistoryException.UnknownVersion,
        is HistoryException.RecordOrder, is HistoryException.EnvelopeManifestMismatch,
        is HistoryException.V1RefusedForHistory, is HistoryException.ChunkOpenFailed,
        -> HistoryTransferFailure.DAMAGED
        is HistoryException.SignatureInvalid -> if (sending) HistoryTransferFailure.NOT_VERIFIED else HistoryTransferFailure.DAMAGED
        is HistoryException.IdentityMismatch, is HistoryException.QrPinMismatch, is HistoryException.QrPinAbsent,
        -> HistoryTransferFailure.NOT_VERIFIED
        is HistoryException.KemKeyIdMismatch -> HistoryTransferFailure.STALE
        is HistoryException.UserMismatch -> HistoryTransferFailure.OTHER_ACCOUNT
        is HistoryException.NoHybridKey -> HistoryTransferFailure.DEVICE_NOT_READY
        is HistoryException.LocalKeysUnavailable -> HistoryTransferFailure.THIS_DEVICE_NOT_READY
    }
    is StatusException, is StatusRuntimeException -> HistoryTransferFailure.NETWORK
    is IOException, is SecurityException -> HistoryTransferFailure.PLACE
    else -> HistoryTransferFailure.UNKNOWN
}
