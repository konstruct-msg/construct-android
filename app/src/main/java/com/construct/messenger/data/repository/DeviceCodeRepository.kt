package com.construct.messenger.data.repository

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.HistoryPinStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.devicelink.AccountKeyService
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.SessionManager
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.DeviceCheck
import uniffi.construct_core.readDeviceCheckQr

/** What came of reading another device's code. */
enum class DeviceCodeAnswer {
    /** Its keys are held from now on. */
    KNOWN,
    THIS_DEVICE,
    NOT_LISTED,

    /** The server lists the device with keys its own code does not name. */
    OTHER_KEYS,
    NOT_A_CODE,
}

/**
 * A device of the account that nothing here vouches for is known by the code it shows (TODO 465):
 * the code is read off its screen, so the server cannot put other keys in it.
 */
interface DeviceCodeRepository {
    /** This device's code, for the other one to scan. */
    suspend fun code(): String

    /** Reads the other device's code against what the server lists; throws when it does not answer. */
    suspend fun check(text: String): DeviceCodeAnswer
}

@Singleton
class DeviceCodeRepositoryImpl @Inject constructor(
    private val crypto: CryptoManager,
    private val keystore: KeystoreManager,
    private val sessions: SessionManager,
    private val pins: HistoryPinStore,
    private val accountKeys: AccountKeyService,
) : DeviceCodeRepository {
    override suspend fun code(): String = crypto.deviceCheckQr()

    override suspend fun check(text: String): DeviceCodeAnswer {
        val code = readDeviceCheckQr(text) ?: return DeviceCodeAnswer.NOT_A_CODE
        val account = keystore.getUserId() ?: error("no account")
        val listed = PeerDeviceVetting.offered(sessions.discoverOwnDeviceBundles(account))
        val answer = when (val found = crypto.checkOwnDevice(code, listed, pins.current())) {
            is DeviceCheck.Known -> {
                pins.keep(found.pins)
                accountKeys.refresh()
                DeviceCodeAnswer.KNOWN
            }
            DeviceCheck.ThisDevice -> DeviceCodeAnswer.THIS_DEVICE
            DeviceCheck.NotListed -> DeviceCodeAnswer.NOT_LISTED
            DeviceCheck.OtherKeys -> DeviceCodeAnswer.OTHER_KEYS
        }
        Log.i("DeviceCode", "device=${code.deviceId.take(8)}… answer=$answer")
        return answer
    }
}
