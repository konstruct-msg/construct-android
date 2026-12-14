package com.construct.messenger.data.repository

import com.construct.messenger.data.model.AuthState
import com.construct.messenger.data.model.ConfirmedDeviceLink
import com.construct.messenger.domain.usecase.RegistrationStep
import kotlinx.coroutines.flow.StateFlow
import uniffi.construct_core.DeviceJoinEnd
import uniffi.construct_core.DeviceLinkQr

interface AuthRepository {
    val authState: StateFlow<AuthState>

    /**
     * Establishes identity: registers a new device, or re-authenticates an already
     * registered one (decided internally based on stored device state). [onStep] reports
     * registration progress — see [RegistrationStep]; re-authentication does not use it.
     */
    suspend fun initializeIdentity(username: String?, onStep: (RegistrationStep) -> Unit = {})

    /**
     * Cold-start restore: load private keys, apply the token format guard, re-auth
     * via [com.construct.messenger.domain.usecase.LoginUseCase] if the session is
     * gone, promote the orchestrator, and start [com.construct.messenger.service.MessagingRuntime].
     *
     * @return `true` if an identity is ready ([authState].isInitialized).
     */
    suspend fun restoreSession(): Boolean

    /**
     * Sign in to an existing account with its recovery phrase — this device gets a fresh identity
     * and the account's other devices are signed out. Throws on refusal
     * ([com.construct.messenger.domain.usecase.RecoverRefused]) or the server's error.
     */
    suspend fun recoverAccount(identifier: String, phrase: String)

    /**
     * Join the account whose device showed [offer] (flow A). This device gets a
     * fresh identity, vouched for by that device once its keys are published. Throws on refusal.
     * Only the real repository links; the stand-ins never do.
     */
    suspend fun linkDevice(offer: DeviceLinkQr.Offer): ConfirmedDeviceLink =
        throw UnsupportedOperationException("device linking")

    /** Flow B: register a join request; returns its QR and this device's id. */
    suspend fun submitJoinRequest(): Pair<String, String> = throw UnsupportedOperationException("device linking")

    /** Flow B: null once let in and signed in; otherwise how the wait ended. */
    suspend fun awaitJoin(deviceId: String): DeviceJoinEnd? = throw UnsupportedOperationException("device linking")

    /**
     * `Logout` RPC for this device, drop tokens, stop the runtime, erase. Nothing is sent to
     * contacts. Other devices are taken out by the primary, one `RevokeDevice` each (vault
     * decisions/access-renews-by-device-signature п. 5); `all_devices` never took them out.
     */
    suspend fun logout()

    /**
     * Asks the server to delete the account (`UserService.DeleteAccount`, confirmation "DELETE",
     * as iOS sends). Returns normally only on the server's yes; throws otherwise. The caller erases
     * the device afterwards — this does not.
     */
    suspend fun deleteAccount()
}
