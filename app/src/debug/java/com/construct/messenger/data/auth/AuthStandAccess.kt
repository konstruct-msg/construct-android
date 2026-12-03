package com.construct.messenger.data.auth

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.stealth.StealthSenderService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** In-process instrumentation access for `RefusedAccessTokenStandTest`, debug APK only. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AuthStandAccess {
    fun crypto(): CryptoManager
    fun keystore(): KeystoreManager
    fun grpc(): GrpcClient
    fun stealthSender(): StealthSenderService
}
