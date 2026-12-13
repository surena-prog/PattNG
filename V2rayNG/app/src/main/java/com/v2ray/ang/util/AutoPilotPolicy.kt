package com.v2ray.ang.util

import com.v2ray.ang.dto.entities.NetworkMemoryEntry
import java.net.URI

/**
 * The pure half of AutoPilot: how long a memory lives, what a probe result does to it, which
 * candidate a failover takes next, and when a switch may happen at all. No Android reads, no
 * storage, no clocks of its own — every decision takes its `nowMs` and its inputs, so every
 * decision has a JVM test.
 */
object AutoPilotPolicy {

    /** A network's memory counts until it is this old without a success; 30 days, like a lease. */
    const val MEMORY_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** At most this many networks keep a memory; the oldest expired entries leave first. */
    const val MAX_MEMORY_ENTRIES = 32

    /** The first probe waits this long after the core starts: an Aether session warms for up to
     *  thirty seconds, and a tunnel still coming up must not be judged as a dead one. */
    const val PROBE_INITIAL_DELAY_MS = 45_000L

    /** Probes repeat on this cadence while the service runs. */
    const val PROBE_INTERVAL_MS = 30_000L

    /** One probe gives up after this long; a stalled connect counts as a failed probe. */
    const val PROBE_TIMEOUT_MS = 4_000L

    /** This many consecutive failed probes, and the tunnel is treated as dead. */
    const val FAILURE_THRESHOLD = 3

    /** No two failovers on one network closer together than this, restart of the service included. */
    const val FAILOVER_COOLDOWN_MS = 90_000L

    /** At most this many failovers per network until a probe succeeds or the network changes. */
    const val MAX_SWITCHES_PER_ROUND = 5

    /** A success is written back at most this often while it keeps coming, so a healthy session
     *  does not rewrite its memory on every probe. */
    const val SUCCESS_RECORD_INTERVAL_MS = 60_000L

    /** Where a probe connects: the host and port of the configured delay-test URL. */
    data class ProbeTarget(val host: String, val port: Int)

    /**
     * Pure: the [ProbeTarget] of a delay-test URL such as `https://www.gstatic.com/generate_204`,
     * or null when the URL names no host or a scheme with no well-known port — a probe then does
     * not run rather than guess one.
     */
    fun probeTarget(delayTestUrl: String): ProbeTarget? {
        val uri = try {
            URI(delayTestUrl.trim())
        } catch (e: Exception) {
            return null
        }
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> uri.port.takeIf { it > 0 } ?: return null
        }
        return ProbeTarget(host, port)
    }

    /**
     * Pure: whether [entry] has gone too long without a success to be remembered. An entry that
     * has never seen a success ([NetworkMemoryEntry.successAt] of 0) is expired the same way, so
     * a failover's record never becomes an auto-selection on its own.
     */
    fun isExpired(entry: NetworkMemoryEntry, nowMs: Long): Boolean =
        entry.successAt <= 0L || nowMs - entry.successAt > MEMORY_TTL_MS || nowMs < entry.successAt

    /**
     * Pure: the memory after a probe answered on [guid]. The round of failovers resets with the
     * success, and a success that repeats within [SUCCESS_RECORD_INTERVAL_MS] on the same profile
     * leaves the entry equal, which is what tells the caller not to write it.
     */
    fun afterSuccess(prev: NetworkMemoryEntry?, guid: String, nowMs: Long): NetworkMemoryEntry {
        val base = prev?.takeUnless { isExpired(it, nowMs) }
        if (base != null &&
            base.guid == guid &&
            nowMs - base.successAt in 0..SUCCESS_RECORD_INTERVAL_MS
        ) {
            return base
        }
        return NetworkMemoryEntry(guid = guid, successAt = nowMs, switches = 0, switchedAt = 0L)
    }

    /**
     * Pure: the memory after a failover switched this network to [guid]. The switch counts
     * against [MAX_SWITCHES_PER_ROUND] across daemon restarts, and the entry stays without a
     * success until a probe answers on the new profile — so a switch alone never becomes
     * something to auto-select.
     */
    fun afterSwitch(prev: NetworkMemoryEntry?, guid: String, nowMs: Long): NetworkMemoryEntry = NetworkMemoryEntry(
        guid = guid,
        successAt = 0L,
        switches = (prev?.switches ?: 0) + 1,
        switchedAt = nowMs,
    )

    /**
     * Pure: the failover candidates in the order they will be tried — the profile this network
     * remembers first, then the profiles with a measured delay from fastest to slowest, then the
     * untested ones in the order the group stores them. [currentGuid] never appears; a candidate
     * named twice appears once.
     *
     * @param pool every profile that may be tried, typically the current group plus the remembered
     *   profile when it belongs to another one.
     * @param delays the measured test delay per guid, absent or non-positive meaning untested.
     */
    fun orderCandidates(
        currentGuid: String,
        pool: List<String>,
        memoryGuid: String?,
        delays: Map<String, Long>,
    ): List<String> {
        val seen = LinkedHashSet<String>()
        if (!memoryGuid.isNullOrBlank() && memoryGuid != currentGuid) seen.add(memoryGuid)
        for (guid in pool) {
            if (guid != currentGuid && guid.isNotBlank()) seen.add(guid)
        }
        val remembered = seen.filter { it == memoryGuid }
        val rest = seen.filterNot { it == memoryGuid }
        val tested = rest.filter { (delays[it] ?: 0L) > 0L }.sortedBy { delays[it] ?: Long.MAX_VALUE }
        val untested = rest.filter { (delays[it] ?: 0L) <= 0L }
        return remembered + tested + untested
    }

    /**
     * Pure: whether the watchdog may switch now. The threshold of consecutive failures must have
     * passed, the cooldown since the last switch must have run, the round's cap must not be used
     * up, and no switch may already be on its way.
     */
    fun maySwitch(
        consecutiveFailures: Int,
        switches: Int,
        switchedAt: Long,
        nowMs: Long,
        switching: Boolean,
    ): Boolean = !switching &&
        consecutiveFailures >= FAILURE_THRESHOLD &&
        switches < MAX_SWITCHES_PER_ROUND &&
        nowMs - switchedAt >= FAILOVER_COOLDOWN_MS

    /**
     * Pure: which profile a fresh start on this network takes, or null to keep the selection.
     * The remembered profile wins only when it still exists, is a profile a start can run, and is
     * not already selected.
     */
    fun rememberedGuid(
        entry: NetworkMemoryEntry?,
        nowMs: Long,
        currentGuid: String?,
        exists: (String) -> Boolean,
        runnable: (String) -> Boolean,
    ): String? {
        if (entry == null || isExpired(entry, nowMs)) return null
        val guid = entry.guid
        if (guid.isBlank() || guid == currentGuid) return null
        if (!exists(guid) || !runnable(guid)) return null
        return guid
    }

    /**
     * Pure: the running count of consecutive failed probes. A success clears it to zero; failures
     * add up so that one dropped packet never switches a profile.
     */
    fun nextFailureCount(consecutiveFailures: Int, probeSucceeded: Boolean): Int =
        if (probeSucceeded) 0 else consecutiveFailures + 1
}
