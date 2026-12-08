package com.construct.messenger.data.repository

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.FakeContactStore
import com.construct.messenger.data.local.FakeSessionBlobStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionBlobStore
import uniffi.construct_core.BlockSyncDisposition.DROP
import uniffi.construct_core.BlockSyncDisposition.RETRY
import uniffi.construct_core.BlockWish
import uniffi.construct_core.BlockWishes
import uniffi.construct_core.LocalStore
import com.construct.messenger.data.local.CoreSessionBlobStore
import java.nio.file.Files
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.verify
import org.mockito.kotlin.never
import shared.proto.services.v1.UserServiceGrpcKt.UserServiceCoroutineImplBase
import shared.proto.services.v1.UserServiceGrpcKt.UserServiceCoroutineStub
import shared.proto.services.v1.UserServiceOuterClass.BlockUserRequest
import shared.proto.services.v1.UserServiceOuterClass.BlockUserResponse
import shared.proto.services.v1.UserServiceOuterClass.BlockedUser
import shared.proto.services.v1.UserServiceOuterClass.GetBlockedUsersRequest
import shared.proto.services.v1.UserServiceOuterClass.GetBlockedUsersResponse
import shared.proto.services.v1.UserServiceOuterClass.UnblockUserRequest
import shared.proto.services.v1.UserServiceOuterClass.UnblockUserResponse

/** TODO 378 B4: real core rules/CFE, Android IO and a real in-process gRPC stub. */
class BlockSyncTest {
    private val blobs = FaultStore()
    private val queue = BlockSyncQueue(blobs)
    private val block = BlockWish("a", true, null)
    private val unblock = BlockWish("a", false, null)

    private class FaultStore : SessionBlobStore {
        val kept = FakeSessionBlobStore()
        var readFailure: Exception? = null
        var writeFailure: Exception? = null
        var removeFailure: Exception? = null
        override suspend fun get(key: String): ByteArray? {
            readFailure?.let { throw it }
            return kept.get(key)
        }
        override suspend fun put(key: String, bytes: ByteArray) {
            writeFailure?.let { throw it }
            kept.put(key, bytes)
        }
        override suspend fun remove(key: String) {
            removeFailure?.let { throw it }
            writeFailure?.let { throw it }
            kept.remove(key)
        }
        override suspend fun withPrefix(prefix: String) = kept.withPrefix(prefix)
    }

    @Test
    fun `a read failure cannot overwrite the waiting wish`() = runTest {
        queue.record("a", unblock.blocked, unblock.reason)
        val failure = IOException("read failed")
        blobs.readFailure = failure
        assertSame(failure, runCatching { queue.record("b", block.blocked, block.reason) }.exceptionOrNull())
        blobs.readFailure = null
        assertEquals(listOf(unblock), queue.pending())
    }

    @Test
    fun `a failed settlement reports the failure and keeps the wish`() = runTest {
        queue.record("a", unblock.blocked, unblock.reason)
        val failure = IOException("save failed")
        blobs.writeFailure = failure
        assertSame(failure, runCatching { queue.confirm(unblock) }.exceptionOrNull())
        blobs.writeFailure = null
        assertEquals(listOf(unblock), queue.pending())
    }

    // --- the queue ---

    /** Mutation: keep a waiting wish (`if (userId !in all)`) — the unblock is lost behind the block. */
    @Test
    fun `the latest wish replaces one still waiting`() = runTest {
        queue.record("a", block.blocked, block.reason)
        queue.record("a", unblock.blocked, unblock.reason)
        assertEquals(listOf(unblock), queue.pending())
    }

    /** Mutation: `confirm` removes whatever is queued — an unblock made mid-flight is never sent. */
    @Test
    fun `only the wish that was sent leaves the queue`() = runTest {
        queue.record("a", block.blocked, block.reason)
        val sent = queue.pending().single()
        queue.record("a", unblock.blocked, unblock.reason) // while the block was in flight
        queue.confirm(sent)
        assertEquals(listOf(unblock), queue.pending())

        queue.confirm(unblock)
        assertEquals(emptyList<BlockWish>(), queue.pending())
    }

    @Test
    fun `the queue outlives the process, reason included`() = runTest {
        queue.record("a", true, "spam")
        queue.record("b", unblock.blocked, unblock.reason)
        assertEquals(listOf(BlockWish("a", true, "spam"), unblock.copy(accountId = "b")), BlockSyncQueue(blobs).pending())
    }

    // --- retry or drop ---

    /** Mutation: UNAUTHENTICATED → Drop — a wish sent while the session renews is thrown away. */
    @Test
    fun `the path failing or a session renewing is tried again`() {
        for (code in listOf(Status.UNAVAILABLE, Status.DEADLINE_EXCEEDED, Status.CANCELLED, Status.UNAUTHENTICATED, Status.UNKNOWN, Status.ABORTED, Status.RESOURCE_EXHAUSTED)) {
            assertEquals(code.code.name, RETRY, BlockSync.disposition(code.asException()))
        }
        assertEquals(RETRY, BlockSync.disposition(Status.UNAVAILABLE.asRuntimeException()))
        assertEquals(RETRY, BlockSync.disposition(IllegalStateException("unclassified")))
        assertEquals("no status: the path", RETRY, BlockSync.disposition(IOException("reset")))
    }

    /** Mutation: every failure → Retry — a refused wish blocks the queue forever. */
    @Test
    fun `a server refusal is dropped`() {
        for (code in listOf(Status.NOT_FOUND, Status.INVALID_ARGUMENT, Status.PERMISSION_DENIED, Status.FAILED_PRECONDITION)) {
            assertEquals(code.code.name, DROP, BlockSync.disposition(code.asException()))
        }
    }

    // --- what the read-back adopts ---

    /** Mutation: drop either filter — a queued unblock is overridden, or a shown block counted again. */
    @Test
    fun `only a server row not shown here and not queued is adopted`() = runTest {
        queue.record("b", false)
        val adopt = queue.toAdopt(listOf("a", "b", "c", "a", ""), listOf("c"))
        assertEquals(listOf("a"), adopt)
    }

    // --- the pass, over a real stub ---

    private val name = InProcessServerBuilder.generateName()
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private var serverList = listOf<String>()
    private var unavailable = 0
    private var refuse = false
    private var onBlock: suspend (BlockUserRequest) -> Unit = {}
    private var onUnblock: suspend () -> Unit = {}
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel
    private val contacts = FakeContactStore()
    private val grpc: GrpcClient = mock()
    private val keystore: KeystoreManager = mock { on { getUserId() } doReturn "me" }
    private val pauses = mutableListOf<Long>()
    private lateinit var sync: BlockSyncService

    @Before
    fun start() {
        server = InProcessServerBuilder.forName(name).directExecutor().addService(object : UserServiceCoroutineImplBase() {
            override suspend fun blockUser(request: BlockUserRequest): BlockUserResponse {
                calls += "block ${request.userId}"
                onBlock(request)
                fail()
                return BlockUserResponse.newBuilder().setSuccess(true).build()
            }

            override suspend fun unblockUser(request: UnblockUserRequest): UnblockUserResponse {
                calls += "unblock ${request.userId}"
                onUnblock()
                fail()
                return UnblockUserResponse.newBuilder().setSuccess(true).build()
            }

            override suspend fun getBlockedUsers(request: GetBlockedUsersRequest): GetBlockedUsersResponse {
                calls += "list"
                return GetBlockedUsersResponse.newBuilder()
                    .addAllBlockedUsers(serverList.map { BlockedUser.newBuilder().setUserId(it).build() }).build()
            }
        }).build().start()
        channel = InProcessChannelBuilder.forName(name).directExecutor().build()
        whenever(grpc.user).thenReturn(UserServiceCoroutineStub(channel))
        sync = BlockSyncService(queue, grpc, keystore, contacts, CoroutineScope(Dispatchers.Unconfined)) { pauses += it }
    }

    private fun fail() {
        if (refuse) throw Status.NOT_FOUND.asException()
        if (unavailable > 0) {
            unavailable--
            throw Status.UNAVAILABLE.asException()
        }
    }

    @After
    fun stop() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    /** The defect itself: an unblock the path lost the first time reaches the server after all. */
    @Test
    fun `a lost unblock is sent again until the server answers, then the list is read`() = runTest {
        unavailable = 2
        queue.record("a", unblock.blocked, unblock.reason)
        sync.pass()
        assertEquals(listOf("unblock a", "unblock a", "unblock a", "list"), calls)
        assertEquals(listOf(2_000L, 10_000L), pauses)
        assertTrue(queue.pending().isEmpty())
    }

    /** Mutation: read back with the queue still waiting — the stale server row would be adopted over the queued unblock. */
    @Test
    fun `the list is not read while the queue cannot drain`() = runTest {
        unavailable = Int.MAX_VALUE
        serverList = listOf("a")
        contacts.ensure("a")
        queue.record("a", unblock.blocked, unblock.reason)
        sync.pass()
        assertEquals(List(5) { "unblock a" }, calls)
        assertEquals(listOf(2_000L, 10_000L, 30_000L, 120_000L), pauses)
        assertFalse("list" in calls)
        assertEquals(listOf(unblock), queue.pending())
        assertFalse(contacts.get("a")!!.isBlocked)
    }

    @Test
    fun `a refused wish leaves the queue`() = runTest {
        refuse = true
        queue.record("a", block.blocked, block.reason)
        sync.pass()
        assertTrue(queue.pending().isEmpty())
        assertEquals(listOf("block a", "list"), calls)
    }

    /** Mutation: skip the read-back — the row that refuses calls stays invisible here. */
    @Test
    fun `a server row this device does not show is shown`() = runTest {
        serverList = listOf("a", "a", "b", "stranger", "")
        contacts.ensure("b")
        contacts.setBlocked("b", true)
        contacts.ensure("a")
        sync.pass()
        assertTrue(contacts.get("a")!!.isBlocked)
        assertTrue(contacts.get("b")!!.isBlocked)
        assertEquals(null, contacts.get("stranger"))
    }

    @Test
    fun `a newer wish survives a refusal while the old wish is in flight`() = runTest {
        serverList = listOf("a") // the server still holds the old block
        contacts.ensure("a")
        onBlock = { request ->
            assertEquals("me", request.blockerUserId)
            assertEquals("spam", request.reason)
            queue.record(request.userId, false)
        }
        refuse = true
        queue.record("a", true, "spam")
        sync.pass()
        assertEquals(listOf(unblock), queue.pending())
        assertFalse("read-back must not override the newer unblock", contacts.get("a")!!.isBlocked)
        assertEquals(listOf("block a", "list"), calls)
        refuse = false
        sync.pass()
        assertEquals(listOf("block a", "list", "unblock a", "list"), calls)
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun `a read failure stops the pass before any RPC`() = runTest {
        blobs.readFailure = IOException("read failed")
        assertSame(blobs.readFailure, runCatching { sync.pass() }.exceptionOrNull())
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `a storage failure after the server answer stops the pass`() = runTest {
        queue.record("a", false)
        val failure = IOException("cannot save answer")
        onUnblock = { blobs.writeFailure = failure }
        assertSame(failure, runCatching { sync.pass() }.exceptionOrNull())
        assertEquals(listOf("unblock a"), calls)
        assertTrue(pauses.isEmpty())
        blobs.writeFailure = null
        assertEquals(listOf(unblock), queue.pending())
    }

    @Test
    fun `a request whose wish was not saved starts no RPC`() = runTest {
        blobs.writeFailure = IOException("cannot record")
        val service = BlockSyncService(queue, grpc, keystore, contacts, this) { pauses += it }
        service.request("a", true)
        runCurrent()
        verify(grpc, never()).user
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `cancellation escapes the queue and request without IO or RPC`() = runTest {
        queue.record("a", false)
        val cancelled = CancellationException("cancelled")
        blobs.readFailure = cancelled
        assertSame(cancelled, runCatching { queue.record("b", true) }.exceptionOrNull())
        assertSame(cancelled, runCatching { sync.request("b", true) }.exceptionOrNull())
        assertTrue(calls.isEmpty())
        blobs.readFailure = null
        assertEquals(listOf(unblock), queue.pending())
    }

    // Earlier JSON is a fixture of the old Android writer, independent of production key names.
    private val earlier = """{"a":{"blocked":true,"reason":"spam"},"b":{"blocked":false},"":{"blocked":true}}""".toByteArray()
    private val migrated = listOf(BlockWish("a", true, "spam"), BlockWish("b", false, null))

    @Test
    fun `earlier JSON moves once to a core CFE envelope`() = runTest {
        blobs.kept.put("block-sync:pending.v1", earlier)
        assertEquals(migrated, queue.pending())
        assertEquals(null, blobs.kept.get("block-sync:pending.v1"))
        val kept = blobs.kept.get("block-sync:pending")!!
        BlockWishes.fromBytes(kept).use { assertEquals(migrated, it.pending()) }
        assertEquals(migrated, BlockSyncQueue(blobs).pending())
    }

    @Test
    fun `failed CFE write leaves earlier JSON intact`() = runTest {
        blobs.kept.put("block-sync:pending.v1", earlier)
        val failure = IOException("cannot migrate")
        blobs.writeFailure = failure
        assertSame(failure, runCatching { queue.pending() }.exceptionOrNull())
        assertArrayEquals(earlier, blobs.kept.get("block-sync:pending.v1"))
        assertEquals(null, blobs.kept.get("block-sync:pending"))
        blobs.writeFailure = null
        assertEquals(migrated, queue.pending())
    }

    @Test
    fun `a crash between CFE write and JSON deletion cannot restore stale wishes`() = runTest {
        // The empty CFE is newer: those earlier wishes have already been settled.
        queue.record("a", false)
        queue.confirm(unblock)
        blobs.kept.put("block-sync:pending.v1", earlier)
        assertNotNull(blobs.kept.get("block-sync:pending"))
        assertTrue(BlockSyncQueue(blobs).pending().isEmpty())
        assertEquals(null, blobs.kept.get("block-sync:pending.v1"))
    }

    @Test
    fun `failed JSON cleanup leaves both copies and the next load completes the move`() = runTest {
        blobs.kept.put("block-sync:pending.v1", earlier)
        val failure = IOException("cannot remove JSON")
        blobs.removeFailure = failure
        assertSame(failure, runCatching { queue.pending() }.exceptionOrNull())
        assertArrayEquals(earlier, blobs.kept.get("block-sync:pending.v1"))
        BlockWishes.fromBytes(blobs.kept.get("block-sync:pending")!!).use { assertEquals(migrated, it.pending()) }
        blobs.removeFailure = null
        assertEquals(migrated, BlockSyncQueue(blobs).pending())
        assertEquals(null, blobs.kept.get("block-sync:pending.v1"))
    }

    @Test
    fun `malformed earlier JSON is preserved and blocks overwriting`() = runTest {
        val broken = """{"a":{"reason":"spam"}}""".toByteArray()
        blobs.kept.put("block-sync:pending.v1", broken)
        assertNotNull(runCatching { queue.record("b", true) }.exceptionOrNull())
        assertArrayEquals(broken, blobs.kept.get("block-sync:pending.v1"))
        assertEquals(null, blobs.kept.get("block-sync:pending"))
    }

    @Test
    fun `malformed CFE follows the core empty state policy`() = runTest {
        blobs.kept.put("block-sync:pending", byteArrayOf(1, 2, 3))
        assertTrue(queue.pending().isEmpty())
    }

    @Test
    fun `the JSON reader is not past its removal date`() {
        assertTrue(LocalDate.now().isBefore(LocalDate.parse(LegacyBlockWishes.LAST_DAY)))
    }
}

/** Real encrypted store on disk, closed and reopened: opaque CFE survives the process. */
class BlockSyncOnDiskTest {
    @Test
    fun `wishes survive reopen without exposing the account or reason in files`() = runTest {
        val dir = Files.createTempDirectory("block-sync").toFile()
        val path = File(dir, "construct.db").path
        val key = ByteArray(32) { 5 }
        try {
            LocalStore(path, key).use { core ->
                BlockSyncQueue(CoreSessionBlobStore(core)).record("Unmistakable-Account", true, "Unmistakable-Reason")
            }
            val bytes = dir.listFiles()!!.map { it.readBytes().toString(Charsets.ISO_8859_1) }
            assertTrue(bytes.isNotEmpty())
            assertFalse(bytes.any { "Unmistakable" in it })
            LocalStore(path, key).use { core ->
                val store = CoreSessionBlobStore(core)
                val expected = listOf(BlockWish("Unmistakable-Account", true, "Unmistakable-Reason"))
                assertEquals(expected, BlockSyncQueue(store).pending())
                BlockWishes.fromBytes(store.get("block-sync:pending")!!).use { assertEquals(expected, it.pending()) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
