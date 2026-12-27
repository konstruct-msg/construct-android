package com.construct.messenger.data.repository

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.IssuedInviteRecord
import com.construct.messenger.data.local.IssuedInviteStore
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.ContactRecord
import com.construct.messenger.data.local.resolvedName
import com.construct.messenger.data.model.Contact
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.invite.AccountAddressBook
import com.construct.messenger.invite.InviteException
import com.construct.messenger.invite.InviteGenerator
import com.construct.messenger.invite.InviteVerifier
import com.construct.messenger.invite.MintedInvite
import com.construct.messenger.invite.OwnAccountAddress
import com.construct.messenger.ui.UserError
import com.construct.messenger.util.DisplayNameGenerator
import com.google.protobuf.ByteString
import io.grpc.Status
import io.grpc.StatusRuntimeException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import shared.proto.services.v1.InviteServiceOuterClass.AcceptInviteRequest
import shared.proto.services.v1.InviteServiceOuterClass.InviteToken
import shared.proto.services.v1.InviteServiceOuterClass.RevokeInviteRequest
import shared.proto.services.v1.UserServiceOuterClass.CheckUsernameAvailabilityRequest
import shared.proto.services.v1.UserServiceOuterClass.ContactRequestAction
import shared.proto.services.v1.UserServiceOuterClass.ContactRequestStatus
import shared.proto.services.v1.UserServiceOuterClass.GetContactRequestsResponse
import shared.proto.services.v1.UserServiceOuterClass.FindUserRequest
import shared.proto.services.v1.UserServiceOuterClass.GetContactRequestsRequest
import shared.proto.services.v1.UserServiceOuterClass.GetUserProfileRequest
import shared.proto.services.v1.UserServiceOuterClass.RespondToContactRequestRequest
import shared.proto.services.v1.UserServiceOuterClass.SendContactRequestRequest
import shared.proto.services.v1.UserServiceOuterClass.SetDiscoverableRequest
import uniffi.construct_core.AddressSource
import com.construct.messenger.invite.b64encode
import uniffi.construct_core.Invite

@Singleton
class ContactsRepositoryImpl @Inject constructor(
    private val store: ContactStore,
    private val keystoreManager: KeystoreManager,
    private val generator: InviteGenerator,
    private val verifier: InviteVerifier,
    private val grpcClient: GrpcClient,
    private val issuedInviteStore: IssuedInviteStore,
    private val addressBook: AccountAddressBook,
    private val accountRepository: AccountRepository,
    private val ownAddress: OwnAccountAddress,
    private val requestLedger: ContactRequestLedger,
    private val peerDevices: PeerDeviceRegistry,
    private val atRisk: com.construct.messenger.data.local.AtRiskSessionStore,
) : ContactsRepository {

    private val incoming = MutableStateFlow<List<IncomingContactRequest>>(emptyList())
    override val incomingRequests: Flow<List<IncomingContactRequest>> = incoming.asStateFlow()

    override val contacts: Flow<List<Contact>> = combine(store.observeContacts(), atRisk.observe()) { rows, marked ->
        // Away only when none of their devices is heard from: a second device that lies in a drawer, or
        // one that left the account and will never write again, says nothing about the contact.
        val atRiskAccounts = marked.values.toSet().filterTo(mutableSetOf()) { account ->
            val devices = peerDevices.knownDevices(account)
            devices.isNotEmpty() && devices.all { it.deviceId in marked }
        }
        rows.map {
            Contact(
                userId = it.id,
                displayName = it.resolvedName(it.id),
                username = it.username,
                securityNotice = SecurityNotice.of(it.securityNotice),
                ktStatus = com.construct.messenger.data.model.KtStatus.of(it.ktStatus),
                localName = it.localName,
                avatar = it.avatarData,
                sessionAtRisk = it.id in atRiskAccounts,
            )
        }
    }

    override val blocked: Flow<List<Contact>> = store.observeBlocked().map { rows ->
        rows.map {
            Contact(
                userId = it.id,
                displayName = it.resolvedName(it.id),
                username = it.username,
                localName = it.localName,
            )
        }
    }

    override suspend fun mintLink(): MintedInvite = journal("link", sitting = null) { userId ->
        generator.mintLink(userId)
    }

    override suspend fun mintQr(sitting: String): MintedInvite = journal("qr", sitting) { userId ->
        generator.mintQr(userId, username = accountRepository.cachedUsername())
    }

    /** Every invite is journalled, so it can be listed and revoked by its jti. */
    private suspend fun journal(kind: String, sitting: String?, mint: (String) -> MintedInvite): MintedInvite {
        // A stored address the server names as another account's is deleted, and the mint refuses.
        ownAddress.checkBeforeInvite()
        val userId = keystoreManager.getUserId() ?: error("not authenticated")
        val minted = mint(userId)
        issuedInviteStore.record(
            IssuedInviteRecord(
                jti = minted.jti,
                kind = kind,
                issuedAtEpochSec = minted.issuedAtEpochSec,
                ttlSeconds = minted.ttlSeconds,
                sitting = sitting,
            ),
        )
        return minted
    }

    override suspend fun accept(raw: String): AcceptInviteResult {
        return try {
            // Contacts are made only by an account whose address this device knows — the gate on
            // the scan and link surfaces says why; this is the backstop for a link opened directly.
            if (keystoreManager.getOwnAccountAddress() == null) throw InviteException.NoAccountAddress
            val invite = verifier.decode(raw)
            // Before the server sees it: an accept burns the invite, and it stays good for the person it is for.
            if (invite.uuid.equals(keystoreManager.getUserId(), ignoreCase = true)) throw InviteException.OwnInvite
            val verified = verifier.verify(invite)
            val request = AcceptInviteRequest.newBuilder()
                .setInvite(invite.toProto())
                .build()
            val response = grpcClient.invite.acceptInvite(request)
            val userId = response.userId.ifEmpty { invite.uuid }
            persistContact(userId, invite, verified.identityPublic)
            AcceptInviteResult.Ok(
                Contact(
                    userId = userId,
                    displayName = invite.un?.takeIf { it.isNotBlank() }
                        ?: DisplayNameGenerator.generate(userId),
                    username = invite.un.orEmpty(),
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: InviteException) {
            Log.w(TAG, "accept invite: ${e.message}")
            AcceptInviteResult.Failed(e.problem.text)
        } catch (e: Exception) {
            Log.w(TAG, "accept invite rpc failed", e)
            AcceptInviteResult.Failed(UserError.from(e).text)
        }
    }

    override suspend fun revoke(jti: String): InviteRevocation {
        return try {
            val response = grpcClient.invite.revokeInvite(
                RevokeInviteRequest.newBuilder().setJti(jti).build(),
            )
            // Either answer is final: burned now, or already redeemed / unknown. Only a missing
            // answer keeps the row, since the invite may still be good.
            issuedInviteStore.delete(jti)
            if (response.success) InviteRevocation.REVOKED else InviteRevocation.ALREADY_USED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "revoke $jti failed", e)
            InviteRevocation.UNCONFIRMED
        }
    }

    override val issuedInvites: Flow<List<IssuedInvite>> = issuedInviteStore.observeAll().map { rows ->
        rows.map { IssuedInvite(it.jti, it.kind, it.issuedAtEpochSec, it.ttlSeconds, it.sitting) }
    }

    override suspend fun findByUsername(username: String): FindUserResult {
        val needle = username.trim().removePrefix("@").lowercase()
        if (needle.isEmpty()) return FindUserResult.Failed(UserError.SOMETHING_WENT_WRONG.text)
        return try {
            val response = grpcClient.user.findUser(
                FindUserRequest.newBuilder().setUsername(needle).build(),
            )
            val id = response.userId
            if (id.isEmpty()) FindUserResult.NotFound else FindUserResult.Found(id)
        } catch (e: StatusRuntimeException) {
            if (e.status.code == Status.Code.NOT_FOUND) {
                FindUserResult.NotFound
            } else {
                Log.w(TAG, "findUser failed: ${e.status.code}", e)
                FindUserResult.Failed(UserError.from(e).text)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "findUser failed", e)
            FindUserResult.Failed(UserError.from(e).text)
        }
    }

    override suspend fun sendContactRequest(userId: String): Boolean {
        return try {
            val response = grpcClient.user.sendContactRequest(
                SendContactRequestRequest.newBuilder().setToUserId(userId).build(),
            )
            // The server's list of sent requests names no recipient: this is how an accepted
            // one is matched to its user later.
            requestLedger.recordSent(response.requestId, userId)
            true
        } catch (e: StatusRuntimeException) {
            Log.w(TAG, "sendContactRequest ${e.status.code}")
            e.status.code == Status.Code.ALREADY_EXISTS
        } catch (e: Exception) {
            Log.w(TAG, "sendContactRequest failed", e)
            false
        }
    }

    override suspend fun refreshRequests() {
        val response = poll() ?: return
        incoming.value = response.incomingList.map {
            IncomingContactRequest(
                requestId = it.requestId,
                fromUserId = it.fromUserId,
                displayName = it.fromDisplayName.ifBlank { DisplayNameGenerator.generate(it.fromUserId) },
                username = it.fromUsername,
            )
        }
        // A request of ours they accepted is a contact now (TODO 157). One whose user this
        // device does not know — sent from another device, or before it kept the map — is left.
        var made = 0
        for (sent in response.sentList) {
            if (sent.status != ContactRequestStatus.CONTACT_REQUEST_STATUS_ACCEPTED) continue
            val userId = requestLedger.sentTo(sent.requestId) ?: continue
            makeContact(userId)
            requestLedger.forgetSent(sent.requestId)
            requestLedger.ack(sent.requestId)
            made++
            Log.i(TAG, "contact made from an accepted request ${userId.take(8)}…")
        }
        // Tell the server now rather than at the next poll, which may be days away; a failure
        // leaves the ids queued.
        if (made > 0) poll()
    }

    /** One `GetContactRequests`, carrying the acks; they leave the queue only once it is answered. */
    private suspend fun poll(): GetContactRequestsResponse? {
        val acks = requestLedger.pendingAcks()
        return try {
            grpcClient.user.getContactRequests(
                GetContactRequestsRequest.newBuilder().addAllAckAccepted(acks).build(),
            ).also { requestLedger.confirmAcks(acks) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getContactRequests failed", e)
            null
        }
    }

    override suspend fun acceptRequest(requestId: String, fromUserId: String): Boolean {
        return try {
            grpcClient.user.respondToContactRequest(
                RespondToContactRequestRequest.newBuilder()
                    .setRequestId(requestId)
                    .setAction(ContactRequestAction.CONTACT_REQUEST_ACTION_ACCEPT)
                    .build(),
            )
            incoming.value = incoming.value.filterNot { it.requestId == requestId }
            makeContact(fromUserId)
            true
        } catch (e: Exception) {
            Log.w(TAG, "acceptRequest failed", e)
            false
        }
    }

    override suspend fun checkUsername(username: String): UsernameAvailability {
        val needle = username.trim().removePrefix("@")
        if (needle.isEmpty()) return UsernameAvailability(false, refusal = UsernameRefusal.INVALID)
        return try {
            val response = grpcClient.user.checkUsernameAvailability(
                CheckUsernameAvailabilityRequest.newBuilder().setUsername(needle).build(),
            )
            if (response.available) {
                UsernameAvailability(true)
            } else {
                UsernameAvailability(false, refusal = UsernameRefusal.of(if (response.hasReason()) response.reason else null))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "checkUsername failed", e)
            UsernameAvailability(false, checkFailed = true)
        }
    }

    override suspend fun setDiscoverable(enabled: Boolean): Boolean {
        return try {
            grpcClient.user.setDiscoverable(
                SetDiscoverableRequest.newBuilder().setDiscoverable(enabled).build(),
            ).discoverable
        } catch (e: Exception) {
            Log.w(TAG, "setDiscoverable failed", e)
            false
        }
    }

    override suspend fun getProfile(userId: String): UserProfile? {
        return try {
            val profile = grpcClient.user.getUserProfile(
                GetUserProfileRequest.newBuilder().setUserId(userId).build(),
            ).profile
            UserProfile(
                userId = profile.userId.ifEmpty { userId },
                displayName = if (profile.hasDisplayName()) profile.displayName else "",
                username = if (profile.hasUsername()) profile.username else "",
            )
        } catch (e: Exception) {
            Log.w(TAG, "getProfile failed", e)
            null
        }
    }

    /** [userId] is a contact, named by their profile when the server has one. Either side of a request. */
    private suspend fun makeContact(userId: String) {
        val existing = store.get(userId)
        store.upsert(
            (existing ?: ContactRecord(id = userId)).copy(
                displayName = existing?.displayName?.ifBlank { null }
                    ?: DisplayNameGenerator.generate(userId),
                isContact = true,
            ),
        )
        getProfile(userId)?.let { profile ->
            val row = store.get(userId) ?: return@let
            store.upsert(
                row.copy(
                    displayName = ContactNames.offered(row, profile.displayName) ?: row.displayName,
                    username = profile.username.ifBlank { row.username },
                ),
            )
        }
    }

    private suspend fun persistContact(userId: String, invite: Invite, identityPublic: ByteArray) {
        val existing = store.get(userId)
        val display = ContactNames.offered(existing, invite.un)
            ?: existing?.displayName?.takeIf { it.isNotBlank() }
            ?: DisplayNameGenerator.generate(userId)
        store.upsert(
            (existing ?: ContactRecord(id = userId)).copy(
                username = invite.un.orEmpty().ifEmpty { existing?.username.orEmpty() },
                displayName = display,
                isContact = true,
                identityPublic = identityPublic,
            ),
        )
        peerDevices.pinInvited(userId, identityPublic)
        // From the signed invite, already checked by the server against the account's recovery
        // key: it outranks a card, and a different pinned one is a security event.
        addressBook.pin(userId, invite.addr, AddressSource.INVITE)
    }

    private companion object {
        const val TAG = "ContactsRepository"
    }
}

/**
 * The decoded invite as the wire message `AcceptInvite` carries. The server rebuilds the
 * canonical string from exactly these fields, so a field dropped here reads as a bad signature on
 * the server for an invite that verified here — `internal` so a test can reach the mapping.
 */
internal fun Invite.toProto(): InviteToken {
    val b = InviteToken.newBuilder()
        .setV(v.toInt())
        .setJti(jti)
        .setUuid(uuid)
        .setServer(server)
        .setTs(ts)
        // The proto carries the signature in base64.
        .setSig(b64encode(sig))
        .setDeviceId(deviceId)
        .setTtl(ttl.toInt())
        // The last field of the canonical string, and the one the server checks against the
        // account's recovery key. `eph_pub` (v1–v3) stays empty: the server refuses a v5 with one.
        .setAddr(ByteString.copyFrom(addr))
    if (!un.isNullOrEmpty()) b.un = un
    return b.build()
}

/**
 * The name a contact goes by, when something other than the contact offers one — the server's
 * profile on accepting a request, the username in an invite. **Canon:** iOS
 * `User+DisplayName.applyServerUsername`, which leaves the name alone while `isSharingWithMe`.
 *
 * A contact who shares their profile named themselves end to end; a server's or an invite's name
 * would quietly replace that until their next profile came. Null: keep what the row has.
 */
internal object ContactNames {
    fun offered(existing: ContactRecord?, name: String?): String? {
        if (existing?.isSharingWithMe == true) return null
        return name?.trim()?.takeIf { it.isNotEmpty() }
    }
}
