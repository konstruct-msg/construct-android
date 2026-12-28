package com.construct.messenger.data.repository

import com.construct.messenger.data.api.SuspensionInterceptor
import com.construct.messenger.data.local.FakeSessionBlobStore
import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.ui.UserError
import com.construct.messenger.ui.components.SuspendedAccountMail
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import io.grpc.StatusException
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.sentinel.v1.SentinelServiceOuterClass.TrustLevel
import uniffi.construct_core.OutgoingKind

/** An account nobody suspended, for the tests of what sends. */
internal fun openAccount() = SuspendedAccount(FakeSessionBlobStore())

internal fun openAccountInterceptor() = SuspensionInterceptor(openAccount())

/** A suspended one. */
internal suspend fun suspendedAccount() = openAccount().also { it.askServer { TrustLevel.TRUST_LEVEL_BANNED_VALUE } }

internal fun suspensionTrailers(value: String = "1") = Metadata().apply {
    put(Metadata.Key.of(SuspendedAccount.METADATA_KEY, Metadata.ASCII_STRING_MARSHALLER), value)
}

class SuspendedAccountTest {
    private val store = FakeSessionBlobStore()
    private val account = SuspendedAccount(store)
    private val refused = Status.FAILED_PRECONDITION.withDescription("Account is suspended")

    /** Mutation: do not save on a change — the second instance is open. */
    @Test
    fun `a refusal closes what a person says, and a restart keeps it`() = runTest {
        account.refused(refused, "1")

        val restarted = SuspendedAccount(store)
        assertFalse("nothing read yet", restarted.isSuspended.value)
        restarted.load()
        for (a in listOf(account, restarted)) {
            assertTrue(a.isSuspended.value)
            assertFalse(a.allows(OutgoingKind.WORDS))
            assertFalse(a.allows(OutgoingKind.CALL))
            assertTrue(a.allows(OutgoingKind.UPKEEP))
            assertTrue(a.allows(OutgoingKind.OWN_DEVICES))
        }
    }

    @Test
    fun `another refusal closes nothing`() = runTest {
        account.refused(refused, null)
        account.refused(refused, "2")
        account.refused(Status.UNAVAILABLE, "1")
        assertTrue(account.allows(OutgoingKind.WORDS))
        assertFalse(account.isSuspended.value)
        assertTrue("nothing to keep", store.rows.isEmpty())
    }

    /** Mutation: treat a failed question as an answer of 0. */
    @Test
    fun `only the server's answer lifts it`() = runTest {
        account.askServer { TrustLevel.TRUST_LEVEL_BANNED_VALUE }
        assertTrue(account.isSuspended.value)

        account.askServer { throw StatusException(Status.UNAVAILABLE) }
        assertTrue(account.isSuspended.value)
        assertFalse(account.allows(OutgoingKind.WORDS))

        account.askServer { TrustLevel.TRUST_LEVEL_TRUSTED_VALUE }
        assertFalse(account.isSuspended.value)
        assertTrue(account.allows(OutgoingKind.WORDS))
        assertTrue(SuspendedAccount(store).allows(OutgoingKind.WORDS))
    }

    /** Mutation: hold the empty state after a failed read — the account stays open for good. */
    @Test
    fun `a store that cannot be read is asked again`() = runTest {
        account.refused(refused, "1")
        var broken = true
        val flaky = object : SessionBlobStore by store {
            override suspend fun get(key: String): ByteArray? = if (broken) error("locked") else store.get(key)
        }
        val restarted = SuspendedAccount(flaky)
        restarted.load()
        broken = false
        assertFalse(restarted.allows(OutgoingKind.WORDS))
        assertTrue(restarted.isSuspended.value)
    }

    /** Mutation: `SuspensionInterceptor` passes the end on without telling the account. */
    @Test
    fun `any call with the token can say it, and its caller hears the end too`() = runTest {
        val told = SuspendedAccount(store, CoroutineScope(Dispatchers.Unconfined))
        var end: Status? = null
        val call = SuspensionInterceptor(told).interceptCall(method, CallOptions.DEFAULT, endingWith(refused, suspensionTrailers()))
        call.start(object : ClientCall.Listener<ByteArray>() {
            override fun onClose(status: Status, trailers: Metadata) { end = status }
        }, Metadata())
        assertEquals(refused, end)
        assertTrue(told.isSuspended.value)
    }

    /** Mutation: ask the code first — "The server could not complete the request". */
    @Test
    fun `the person is told what it is`() {
        assertEquals(UserError.ACCOUNT_SUSPENDED, UserError.from(StatusException(refused, suspensionTrailers())))
        assertEquals(UserError.ACCOUNT_SUSPENDED, UserError.from(RuntimeException(StatusException(refused, suspensionTrailers()))))
        assertEquals(UserError.SERVER_FAILED, UserError.from(StatusException(refused)))
        assertEquals(UserError.SERVER_FAILED, UserError.from(StatusException(refused, suspensionTrailers("2"))))
    }

    @Test
    fun `the letter names the device`() {
        assertEquals("mailto:support@konstruct.cc?subject=A%20b%2Bc&body=ID%3A%20ab12", SuspendedAccountMail.uri("A b+c", "ab12"))
        assertEquals("mailto:support@konstruct.cc?subject=A", SuspendedAccountMail.uri("A", null))
    }

    private object Bytes : MethodDescriptor.Marshaller<ByteArray> {
        override fun stream(value: ByteArray): InputStream = ByteArrayInputStream(value)
        override fun parse(stream: InputStream): ByteArray = stream.readBytes()
    }

    private val method = MethodDescriptor.newBuilder(Bytes, Bytes)
        .setType(MethodDescriptor.MethodType.UNARY).setFullMethodName("test.Service/Call").build()

    private fun endingWith(status: Status, trailers: Metadata) = object : Channel() {
        override fun authority() = "test"
        override fun <ReqT, RespT> newCall(m: MethodDescriptor<ReqT, RespT>, options: CallOptions) = object : ClientCall<ReqT, RespT>() {
            override fun start(listener: Listener<RespT>, headers: Metadata) = listener.onClose(status, trailers)
            override fun request(count: Int) = Unit
            override fun cancel(message: String?, cause: Throwable?) = Unit
            override fun halfClose() = Unit
            override fun sendMessage(message: ReqT) = Unit
        }
    }
}
