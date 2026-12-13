package com.v2ray.ang.dto.entities

/**
 * What one network remembers about the profiles that ran on it, keyed by the network's identity
 * (see `com.v2ray.ang.util.NetworkIdentity`) and persisted as JSON through MmkvManager.
 *
 * [guid] is the profile that last answered a probe on this network, or the one a failover last
 * switched to; [successAt] is when it answered, [switches] how many failovers this network has
 * seen since the last success, and [switchedAt] when the last of them happened. The switch
 * counters outlive the daemon so a dead network cannot cycle through the whole group once per
 * restart.
 */
data class NetworkMemoryEntry(
    var guid: String = "",
    var successAt: Long = 0L,
    var switches: Int = 0,
    var switchedAt: Long = 0L,
)
