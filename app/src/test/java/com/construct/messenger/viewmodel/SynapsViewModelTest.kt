package com.construct.messenger.viewmodel

import com.construct.messenger.R
import com.construct.messenger.data.local.PendingInviteStore
import com.construct.messenger.data.mock.MockChatsRepository
import com.construct.messenger.data.model.Contact
import com.construct.messenger.data.repository.AcceptInviteResult
import com.construct.messenger.data.repository.ChatsRepository
import com.construct.messenger.data.repository.ContactsRepository
import com.construct.messenger.data.repository.FindUserResult
import com.construct.messenger.data.repository.IncomingContactRequest
import com.construct.messenger.invite.InviteException
import com.construct.messenger.invite.MintedInvite
import io.grpc.Status
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SynapsViewModelTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun acceptPasteAddsContactAndClearsField() = runTest {
        val repo = FakeContacts()
        val viewModel = SynapsViewModel(repo, MockChatsRepository(), PendingInviteStore())
        viewModel.onPasteChange("konstruct://add?invite=abc")
        viewModel.accept()
        advanceUntilIdle()

        assertEquals("", viewModel.uiState.value.paste)
        assertEquals(SynapsStatus.Added("swift fox"), viewModel.uiState.value.status)
        assertEquals(1, repo.accepted.size)
    }

    @Test
    fun findAndRequestSendsWhenUserExists() = runTest {
        val repo = FakeContacts().apply { foundId = "u-found" }
        val viewModel = SynapsViewModel(repo, MockChatsRepository(), PendingInviteStore())
        viewModel.onQueryChange("@alice")
        viewModel.findAndRequest()
        advanceUntilIdle()

        assertEquals(listOf("u-found"), repo.requested)
        assertEquals(SynapsStatus.Requested("alice"), viewModel.uiState.value.status)
    }

    @Test
    fun aRefusedInviteShowsItsKindNotItsMessage() = runTest {
        val repo = FakeContacts().apply { acceptError = InviteException.Expired }
        val viewModel = SynapsViewModel(repo, MockChatsRepository(), PendingInviteStore())
        viewModel.onPasteChange("konstruct://add?invite=abc")
        viewModel.accept()
        advanceUntilIdle()

        assertEquals(SynapsStatus.Failed(R.string.invite_error_expired), viewModel.uiState.value.status)
    }

    @Test
    fun noExceptionTextReachesTheState() = runTest {
        val repo = FakeContacts().apply { mintError = IllegalStateException(LEAK) }
        val viewModel = SynapsViewModel(repo, MockChatsRepository(), PendingInviteStore())
        viewModel.shareInvite()
        advanceUntilIdle()
        assertEquals(SynapsStatus.Failed(R.string.error_something_went_wrong), viewModel.uiState.value.status)

        repo.mintError = Status.UNAVAILABLE.withDescription(LEAK).asRuntimeException()
        viewModel.shareInvite()
        advanceUntilIdle()
        assertEquals(SynapsStatus.Failed(R.string.error_no_connection), viewModel.uiState.value.status)

        assertFalse(viewModel.uiState.value.toString().contains("LEAK-1234"))
    }

    @Test
    fun shareInviteStoresLink() = runTest {
        val repo = FakeContacts()
        val viewModel = SynapsViewModel(repo, MockChatsRepository(), PendingInviteStore())
        viewModel.shareInvite()
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.lastMintedLink!!.startsWith("konstruct://add"))
    }

    /** Mutation: the cloud shows an old account beside the new one. */
    @Test
    fun aPersonWithANewAccountIsShownOnce() = runTest {
        val repo = FakeContacts().apply { contacts.value = listOf(Contact("old", "Ann"), Contact("new", "Ann")) }
        val left = MutableStateFlow(setOf("old"))
        val chats = object : ChatsRepository by MockChatsRepository() {
            override val leftAccounts = left
        }
        val viewModel = SynapsViewModel(repo, chats, PendingInviteStore())
        advanceUntilIdle()
        assertEquals(listOf("new"), viewModel.uiState.value.cloud.map { it.userId })

        left.value = emptySet()
        advanceUntilIdle()
        assertEquals(listOf("old", "new"), viewModel.uiState.value.cloud.map { it.userId })
    }

    private companion object {
        const val LEAK = "LEAK-1234 UNAVAILABLE: io exception"
    }
}

private class FakeContacts : ContactsRepository {
    override val contacts = MutableStateFlow<List<Contact>>(emptyList())
    val accepted = mutableListOf<String>()
    var acceptError: InviteException? = null
    var mintError: Exception? = null
    override suspend fun mintLink() = mintError?.let { throw it } ?: MintedInvite(
        jti = "jti",
        issuedAtEpochSec = 1,
        ttlSeconds = 300,
        payload = "payload",
        deepLink = "konstruct://add?invite=payload",
    )
    override suspend fun mintQr(sitting: String): MintedInvite = mintLink()
    override suspend fun accept(raw: String): AcceptInviteResult {
        accepted += raw
        acceptError?.let { return AcceptInviteResult.Failed(it.problem.text) }
        val contact = Contact("u1", "swift fox")
        contacts.value = listOf(contact)
        return AcceptInviteResult.Ok(contact)
    }
    override suspend fun revoke(jti: String) = com.construct.messenger.data.repository.InviteRevocation.REVOKED
    override val incomingRequests = MutableStateFlow<List<IncomingContactRequest>>(emptyList())
    var foundId: String? = null
    val requested = mutableListOf<String>()
    override suspend fun findByUsername(username: String): FindUserResult =
        foundId?.let { FindUserResult.Found(it) } ?: FindUserResult.NotFound
    override suspend fun sendContactRequest(userId: String): Boolean {
        requested += userId
        return true
    }
    override suspend fun refreshRequests() = Unit
    override suspend fun acceptRequest(requestId: String, fromUserId: String) = true
    override suspend fun checkUsername(username: String) =
        com.construct.messenger.data.repository.UsernameAvailability(true)
    override suspend fun setDiscoverable(enabled: Boolean) = true
    override suspend fun getProfile(userId: String) = null
    override val issuedInvites =
        MutableStateFlow<List<com.construct.messenger.data.repository.IssuedInvite>>(emptyList())
}
