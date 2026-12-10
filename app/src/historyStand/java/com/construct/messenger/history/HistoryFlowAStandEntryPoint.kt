package com.construct.messenger.history

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.repository.AuthRepository
import com.construct.messenger.data.repository.MessagesRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Compiled only with -PHISTORY_FLOW_A_STAND=true; no activity, service, or external entry point. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface HistoryFlowAStandEntryPoint {
    fun auth(): AuthRepository
    fun keys(): KeystoreManager
    fun crypto(): CryptoManager
    fun grpc(): GrpcClient
    fun stores(): LocalStores
    fun messages(): MessagesRepository
}
