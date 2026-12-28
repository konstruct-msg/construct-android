package com.construct.messenger.data.api

import com.construct.messenger.data.repository.SuspendedAccount
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.ForwardingClientCallListener
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.Status
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How every call made with the account's token ended, for [SuspendedAccount]: the server may name a
 * suspension on any of them. On the channels that carry `AuthInterceptor` and on no other: a sealed
 * call has no account to be refused.
 */
@Singleton
class SuspensionInterceptor @Inject constructor(private val account: SuspendedAccount) : ClientInterceptor {
    override fun <ReqT, RespT> interceptCall(
        method: MethodDescriptor<ReqT, RespT>,
        callOptions: CallOptions,
        next: Channel,
    ): ClientCall<ReqT, RespT> =
        object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
            override fun start(responseListener: Listener<RespT>, headers: Metadata) {
                super.start(
                    object : ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
                        override fun onClose(status: Status, trailers: Metadata?) {
                            account.callEnded(status, trailers)
                            super.onClose(status, trailers)
                        }
                    },
                    headers,
                )
            }
        }
}
