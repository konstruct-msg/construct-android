package com.construct.messenger.history

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import com.construct.messenger.diagnostics.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import javax.inject.Inject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** [NearbyNames] as the system's DNS-SD, which iOS calls Bonjour. */
class NsdNames @Inject constructor(@ApplicationContext private val context: Context) : NearbyNames {
    private val nsd: NsdManager
        get() = context.getSystemService(NsdManager::class.java) ?: throw NearbyUnavailableException("no NSD on this device")

    override suspend fun <T> advertised(name: String, port: Int, block: suspend () -> T): T {
        repeat(NAME_ATTEMPTS) {
            val offer = Offer()
            nsd.registerService(
                NsdServiceInfo().apply { serviceName = name; serviceType = TYPE; this.port = port },
                NsdManager.PROTOCOL_DNS_SD,
                offer,
            )
            try {
                val given = offer.name.await()
                if (given == name) return block()
                // The offer before this one is not off the network yet; under another name nobody finds us.
                Log.w(TAG, "the name is still taken, asking again")
            } finally {
                withContext(NonCancellable) {
                    if (runCatching { nsd.unregisterService(offer) }.isSuccess) withTimeoutOrNull(GONE_MS) { offer.gone.await() }
                }
            }
            delay(RETRY_MS)
        }
        throw NearbyUnavailableException("the name stays taken")
    }

    override suspend fun find(name: String): List<NearbyPlace> {
        while (true) {
            resolved(seen(name))?.let { return it }
            // Gone between being seen and being asked for, or the system is busy with another.
            delay(RETRY_MS)
        }
    }

    private suspend fun seen(name: String): NsdServiceInfo {
        val found = CompletableDeferred<NsdServiceInfo>()
        val search = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName == name) found.complete(info)
            }

            override fun onStartDiscoveryFailed(type: String, code: Int) {
                found.completeExceptionally(NearbyUnavailableException("search refused: $code"))
            }

            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
        }
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, search)
        try {
            return found.await()
        } finally {
            runCatching { nsd.stopServiceDiscovery(search) }
        }
    }

    // The replacement (API 34) follows a service as it moves; one answer is all we need.
    @Suppress("DEPRECATION")
    private suspend fun resolved(info: NsdServiceInfo): List<NearbyPlace>? {
        val answer = CompletableDeferred<NsdServiceInfo?>()
        nsd.resolveService(
            info,
            object : NsdManager.ResolveListener {
                override fun onServiceResolved(at: NsdServiceInfo) { answer.complete(at) }
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) { answer.complete(null) }
            },
        )
        return withTimeoutOrNull(RESOLVE_MS) { answer.await() }?.let(::placesOf)
    }

    private class Offer : NsdManager.RegistrationListener {
        val name = CompletableDeferred<String>()
        val gone = CompletableDeferred<Unit>()

        override fun onServiceRegistered(info: NsdServiceInfo) { name.complete(info.serviceName) }
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
            name.completeExceptionally(NearbyUnavailableException("offer refused: $code"))
            gone.complete(Unit)
        }
        override fun onServiceUnregistered(info: NsdServiceInfo) { gone.complete(Unit) }
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) { gone.complete(Unit) }
    }

    internal companion object {
        /** What iOS offers and looks for (`NearbyTransferService.serviceType`). */
        const val TYPE = "_construct-transfer._tcp"
        private const val TAG = "HistoryNearby"
        private const val NAME_ATTEMPTS = 5
        private const val RETRY_MS = 1_000L
        private const val RESOLVE_MS = 5_000L
        private const val GONE_MS = 2_000L

        /** IPv4 first: a link-local IPv6 address may come without the interface it belongs to. */
        @Suppress("DEPRECATION")
        fun placesOf(info: NsdServiceInfo): List<NearbyPlace> {
            val hosts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) info.hostAddresses else listOfNotNull(info.host)
            val network = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) info.network else null
            return hosts.sortedBy { it !is Inet4Address }.map { NearbyPlace(InetSocketAddress(it, info.port), network) }
        }
    }
}
