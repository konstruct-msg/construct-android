package com.construct.messenger.invite

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.security.SecurityNotices
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.AddressPin
import uniffi.construct_core.AddressSource
import uniffi.construct_core.accountAddressPin
import uniffi.construct_core.addressPinIsSecurityEvent

/**
 * The address this device holds for an account: ours from [KeystoreManager], a contact's from
 * their row ([com.construct.messenger.data.local.ContactRecord.accountAddress]). `null` when
 * none is known, and the account id is used instead (the core's `account_address_recipient`).
 */
@Singleton
class AccountAddressBook @Inject constructor(
    private val contacts: ContactStore,
    private val keystoreManager: KeystoreManager,
    private val securityNotices: SecurityNotices,
) {
    suspend fun of(accountId: String): ByteArray? {
        if (accountId == keystoreManager.getUserId()) return keystoreManager.getOwnAccountAddress()
        return contacts.get(accountId)?.accountAddress?.takeIf { it.size == AccountAddress.LENGTH }
    }

    /**
     * Applies a contact's address by the core's pin rule (`account_address_pin`), onto a row that already exists: a
     * sender must not be able to put a contact in our store by sending to us.
     *
     * A conflict is a security event ([SecurityNotices]): a banner in their chat until the user
     * acknowledges it, and a notice app-wide.
     */
    suspend fun pin(accountId: String, address: ByteArray, source: AddressSource): AddressPin {
        if (address.size != AccountAddress.LENGTH) return AddressPin.UNCHANGED
        val row = contacts.get(accountId) ?: return AddressPin.UNCHANGED
        val outcome = accountAddressPin(row.accountAddress, address, source)
        if (outcome == AddressPin.PINNED || outcome == AddressPin.CONFLICT_REPLACED) {
            contacts.setAccountAddress(accountId, address)
        }
        if (addressPinIsSecurityEvent(outcome)) {
            Log.w(TAG, "ADDRESS: ${accountId.take(8)}… named a different account address ($source) — $outcome")
            securityNotices.raise(accountId, SecurityNotice.ADDRESS_CHANGED)
        }
        return outcome
    }

    private companion object {
        const val TAG = "AccountAddressBook"
    }
}
