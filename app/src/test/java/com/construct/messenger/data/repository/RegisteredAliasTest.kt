package com.construct.messenger.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import shared.proto.services.v1.UserServiceGrpcKt.UserServiceCoroutineStub
import shared.proto.services.v1.UserServiceOuterClass.GetUserProfileResponse

/**
 * A new account's alias, seen lost on a stand (2026-12-28): Settings said "no username" for an
 * account registered with one, and search could not be turned on for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RegisteredAliasTest {

    private val keystore: KeystoreManager = mock()
    private val grpc: GrpcClient = mock()
    private val user: UserServiceCoroutineStub = mock()

    /** As after a restart: nothing but what the device kept. */
    private fun repository() = AccountRepositoryImpl(
        ApplicationProvider.getApplicationContext<Context>(), keystore, mock(), grpc,
    )

    private suspend fun theServerTellsNoAlias() {
        whenever(grpc.user).thenReturn(user)
        whenever(user.getUserProfile(any(), any())).thenReturn(GetUserProfileResponse.getDefaultInstance())
    }

    @Test
    fun theAliasOutlivesARestart() = runTest {
        theServerTellsNoAlias()
        whenever(keystore.getUserId()).thenReturn("account-1")
        repository().registeredWith("Cass467")

        val later = repository()
        later.refresh()

        assertEquals("cass467", later.account.value?.username)
        assertEquals("cass467", later.cachedUsername())
        assertEquals(false, later.account.value?.discoverable)
    }

    @Test
    fun theNextAccountDoesNotInheritIt() = runTest {
        whenever(keystore.getUserId()).thenReturn("account-1")
        repository().registeredWith("cass467")

        whenever(keystore.getUserId()).thenReturn("account-2")

        assertNull(repository().cachedUsername())
    }

    @Test
    fun theAccountOnScreenShowsIt() = runTest {
        theServerTellsNoAlias()
        whenever(keystore.getUserId()).thenReturn("account-1")
        val repository = repository()
        repository.refresh()

        repository.registeredWith("cass467")

        assertEquals("cass467", repository.account.value?.username)
    }
}
