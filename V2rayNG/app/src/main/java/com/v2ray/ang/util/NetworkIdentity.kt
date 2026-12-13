package com.v2ray.ang.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager

/**
 * Names the network the app is on, so that AutoPilot can remember per network which profile
 * answered instead of one global last-winner.
 *
 * The key is derived without any runtime permission: the router address and the DNS servers of
 * the active physical network (ConnectivityManager, ACCESS_NETWORK_STATE) and the registered
 * operator of a cellular network (TelephonyManager, no permission for the operator code). An SSID
 * would need location permission the app does not hold, so it is deliberately not part of the key.
 */
object NetworkIdentity {

    /**
     * What the key is derived from, gathered by [currentFacts] so that [deriveKey] itself is a
     * pure rule with no Android reads behind it.
     *
     * [wifi] and [cellular] name the transports of the physical network; [gateway] and [dnsServers]
     * come from its link properties and [cellularOperator] is the registered MCC+MNC.
     */
    data class Facts(
        val wifi: Boolean,
        val cellular: Boolean,
        val gateway: String? = null,
        val dnsServers: List<String> = emptyList(),
        val cellularOperator: String? = null,
    )

    /**
     * Pure: the key [facts] stand for, or null when the device is on no network the memory can
     * belong to. Wi-Fi wins over a simultaneous cellular network, the way Android routes by
     * preference, so a phone that keeps both up is keyed by the network traffic actually uses.
     */
    fun deriveKey(facts: Facts): String? = when {
        facts.wifi -> when {
            !facts.gateway.isNullOrBlank() -> "wifi:gw:${facts.gateway}"
            else -> facts.dnsServers.firstOrNull { it.isNotBlank() }?.let { "wifi:dns:$it" }
                ?: "wifi:unknown"
        }

        facts.cellular -> "cell:${facts.cellularOperator?.takeIf { it.isNotBlank() } ?: "unknown"}"
        else -> null
    }

    /** The key of the network the app is on now, or null when none is readable; see [deriveKey]. */
    fun currentKey(context: Context): String? = deriveKey(currentFacts(context))

    /**
     * Reads the facts of the active physical network. The VPN's own network carries
     * [NetworkCapabilities.TRANSPORT_VPN] and is skipped: its transports name the tunnel, not the
     * network underneath it.
     */
    fun currentFacts(context: Context): Facts {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: return Facts(wifi = false, cellular = false)

        var physical: Network? = null
        var wifi = false
        var cellular = false
        for (network in connectivity.allNetworks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            val isCellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            if (!isWifi && !isCellular) continue
            if (physical == null || isWifi) {
                physical = network
                wifi = isWifi
                cellular = isCellular && !isWifi
            }
        }
        if (physical == null) return Facts(wifi = false, cellular = false)

        val linkProperties = connectivity.getLinkProperties(physical)
        val gateway = linkProperties?.routes
            ?.firstOrNull { it.isDefaultRoute }
            ?.gateway
            ?.hostAddress
        val dnsServers = linkProperties?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?: emptyList()
        val operator = if (cellular) registeredOperator(context) else null
        return Facts(
            wifi = wifi,
            cellular = cellular,
            gateway = gateway,
            dnsServers = dnsServers,
            cellularOperator = operator,
        )
    }

    /**
     * The registered operator code (MCC+MNC) of a cellular network. The getter needs no
     * permission, but a radio in an unexpected state raises; there the network keeps a key
     * without an operator rather than none at all.
     */
    private fun registeredOperator(context: Context): String? = try {
        context.getSystemService(TelephonyManager::class.java)?.networkOperator
    } catch (e: SecurityException) {
        null
    }
}
