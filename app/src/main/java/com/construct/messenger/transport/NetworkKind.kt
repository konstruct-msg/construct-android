package com.construct.messenger.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/**
 * What kind of path the phone is on, for a failure line: `wifi`, `cellular`, `ethernet`, `unknown`,
 * `none`, with `+vpn` and `, unvalidated` as they apply. No address and no network id — a tester's
 * log is a file they send us (2026-12-10, an OnePlus whose 35 s download failures said nothing
 * about the network they happened on).
 */
class NetworkKind @Inject constructor(@ApplicationContext private val context: Context) {
    fun describe(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val network = manager.activeNetwork ?: return "none"
        val caps = manager.getNetworkCapabilities(network) ?: return "unknown"
        return of(
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
    }

    companion object {
        /** The decision itself, without an Android framework in the way. */
        internal fun of(wifi: Boolean, cellular: Boolean, ethernet: Boolean, vpn: Boolean, validated: Boolean): String {
            val base = when {
                wifi -> "wifi"
                ethernet -> "ethernet"
                cellular -> "cellular"
                vpn -> "vpn"
                else -> "unknown"
            }
            val withVpn = if (vpn && base != "vpn") "$base+vpn" else base
            return if (validated) withVpn else "$withVpn, unvalidated"
        }
    }
}
