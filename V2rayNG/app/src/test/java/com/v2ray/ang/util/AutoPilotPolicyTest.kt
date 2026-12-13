package com.v2ray.ang.util

import com.v2ray.ang.dto.entities.NetworkMemoryEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoPilotPolicyTest {

    // region probeTarget

    @Test
    fun `probe target of an https url is its host on 443`() {
        val target = AutoPilotPolicy.probeTarget("https://www.gstatic.com/generate_204")
        assertEquals(AutoPilotPolicy.ProbeTarget("www.gstatic.com", 443), target)
    }

    @Test
    fun `probe target of an http url is its host on 80`() {
        val target = AutoPilotPolicy.probeTarget("http://example.org/path")
        assertEquals(AutoPilotPolicy.ProbeTarget("example.org", 80), target)
    }

    @Test
    fun `probe target keeps an explicit port of another scheme`() {
        val target = AutoPilotPolicy.probeTarget("ftp://mirror.example:2121/file")
        assertEquals(AutoPilotPolicy.ProbeTarget("mirror.example", 2121), target)
    }

    @Test
    fun `probe target is null without a scheme or a well-known port`() {
        assertNull(AutoPilotPolicy.probeTarget("www.gstatic.com/generate_204"))
        assertNull(AutoPilotPolicy.probeTarget("ftp://mirror.example/file"))
        assertNull(AutoPilotPolicy.probeTarget(""))
        assertNull(AutoPilotPolicy.probeTarget("https://"))
    }

    // endregion

    // region isExpired

    @Test
    fun `an entry that never saw a success is expired`() {
        assertTrue(AutoPilotPolicy.isExpired(NetworkMemoryEntry(guid = "g", successAt = 0L), nowMs = 1_000L))
    }

    @Test
    fun `an entry within the ttl is not expired and one past it is`() {
        val successAt = 10_000_000_000L
        val entry = NetworkMemoryEntry(guid = "g", successAt = successAt)
        assertFalse(AutoPilotPolicy.isExpired(entry, successAt + AutoPilotPolicy.MEMORY_TTL_MS))
        assertTrue(AutoPilotPolicy.isExpired(entry, successAt + AutoPilotPolicy.MEMORY_TTL_MS + 1))
    }

    @Test
    fun `an entry from the future is expired`() {
        val entry = NetworkMemoryEntry(guid = "g", successAt = 10_000L)
        assertTrue(AutoPilotPolicy.isExpired(entry, nowMs = 5_000L))
    }

    // endregion

    // region afterSuccess

    @Test
    fun `a first success starts a clean memory`() {
        val entry = AutoPilotPolicy.afterSuccess(prev = null, guid = "a", nowMs = 100L)
        assertEquals("a", entry.guid)
        assertEquals(100L, entry.successAt)
        assertEquals(0, entry.switches)
        assertEquals(0L, entry.switchedAt)
    }

    @Test
    fun `a repeated success within the record interval changes nothing`() {
        val first = AutoPilotPolicy.afterSuccess(prev = null, guid = "a", nowMs = 100L)
        val again = AutoPilotPolicy.afterSuccess(prev = first, guid = "a", nowMs = 100L + AutoPilotPolicy.SUCCESS_RECORD_INTERVAL_MS)
        assertEquals(first, again)
    }

    @Test
    fun `a success after the record interval refreshes the timestamp and clears the round`() {
        val proven = AutoPilotPolicy.afterSuccess(prev = null, guid = "a", nowMs = 100L)
        val switched = AutoPilotPolicy.afterSwitch(prev = proven, guid = "b", nowMs = 200L)
        val refreshed = AutoPilotPolicy.afterSuccess(
            prev = switched,
            guid = "b",
            nowMs = 200L + AutoPilotPolicy.SUCCESS_RECORD_INTERVAL_MS + 1,
        )
        assertEquals("b", refreshed.guid)
        assertEquals(200L + AutoPilotPolicy.SUCCESS_RECORD_INTERVAL_MS + 1, refreshed.successAt)
        assertEquals(0, refreshed.switches)
    }

    @Test
    fun `a success on another profile replaces the remembered one`() {
        val proven = AutoPilotPolicy.afterSuccess(prev = null, guid = "a", nowMs = 100L)
        val other = AutoPilotPolicy.afterSuccess(prev = proven, guid = "b", nowMs = 101L)
        assertEquals("b", other.guid)
        assertEquals(101L, other.successAt)
    }

    @Test
    fun `a success after an expired memory starts over`() {
        val stale = NetworkMemoryEntry(guid = "a", successAt = 100L, switches = 5, switchedAt = 200L)
        val nowMs = 100L + AutoPilotPolicy.MEMORY_TTL_MS + 1
        val fresh = AutoPilotPolicy.afterSuccess(prev = stale, guid = "a", nowMs = nowMs)
        assertEquals(nowMs, fresh.successAt)
        assertEquals(0, fresh.switches)
    }

    // endregion

    // region afterSwitch

    @Test
    fun `a first switch counts one and leaves no success to remember`() {
        val entry = AutoPilotPolicy.afterSwitch(prev = null, guid = "b", nowMs = 500L)
        assertEquals("b", entry.guid)
        assertEquals(0L, entry.successAt)
        assertEquals(1, entry.switches)
        assertEquals(500L, entry.switchedAt)
        assertTrue(AutoPilotPolicy.isExpired(entry, nowMs = 501L))
    }

    @Test
    fun `switches add up and demote a proven profile`() {
        val proven = AutoPilotPolicy.afterSuccess(prev = null, guid = "a", nowMs = 100L)
        val first = AutoPilotPolicy.afterSwitch(prev = proven, guid = "b", nowMs = 200L)
        val second = AutoPilotPolicy.afterSwitch(prev = first, guid = "c", nowMs = 300L)
        assertEquals(2, second.switches)
        assertEquals(300L, second.switchedAt)
        assertEquals(0L, second.successAt)
    }

    // endregion

    // region orderCandidates

    @Test
    fun `the remembered profile comes first even when it measured slower`() {
        val ordered = AutoPilotPolicy.orderCandidates(
            currentGuid = "current",
            pool = listOf("fast", "slow", "remembered"),
            memoryGuid = "remembered",
            delays = mapOf("fast" to 50L, "slow" to 900L, "remembered" to 2_000L),
        )
        assertEquals(listOf("remembered", "fast", "slow"), ordered)
    }

    @Test
    fun `tested profiles come before untested ones in stored order`() {
        val ordered = AutoPilotPolicy.orderCandidates(
            currentGuid = "current",
            pool = listOf("untested1", "slow", "fast", "untested2"),
            memoryGuid = null,
            delays = mapOf("fast" to 40L, "slow" to 400L),
        )
        assertEquals(listOf("fast", "slow", "untested1", "untested2"), ordered)
    }

    @Test
    fun `the current profile never appears and duplicates count once`() {
        val ordered = AutoPilotPolicy.orderCandidates(
            currentGuid = "current",
            pool = listOf("current", "a", "a", "", "b"),
            memoryGuid = "a",
            delays = emptyMap(),
        )
        assertEquals(listOf("a", "b"), ordered)
    }

    @Test
    fun `a remembered profile outside the pool still leads`() {
        val ordered = AutoPilotPolicy.orderCandidates(
            currentGuid = "current",
            pool = listOf("a", "b"),
            memoryGuid = "other-group",
            delays = mapOf("a" to 10L),
        )
        assertEquals(listOf("other-group", "a", "b"), ordered)
    }

    @Test
    fun `a remembered profile that is the current one is not repeated`() {
        val ordered = AutoPilotPolicy.orderCandidates(
            currentGuid = "current",
            pool = listOf("a", "b"),
            memoryGuid = "current",
            delays = emptyMap(),
        )
        assertEquals(listOf("a", "b"), ordered)
    }

    // endregion

    // region maySwitch

    @Test
    fun `a switch needs the failure threshold`() {
        assertFalse(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = AutoPilotPolicy.FAILURE_THRESHOLD - 1,
                switches = 0,
                switchedAt = 0L,
                nowMs = AutoPilotPolicy.FAILOVER_COOLDOWN_MS,
                switching = false,
            )
        )
        assertTrue(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = AutoPilotPolicy.FAILURE_THRESHOLD,
                switches = 0,
                switchedAt = 0L,
                nowMs = AutoPilotPolicy.FAILOVER_COOLDOWN_MS,
                switching = false,
            )
        )
    }

    @Test
    fun `the cooldown runs from the last switch`() {
        val switchedAt = 1_000_000L
        val failures = AutoPilotPolicy.FAILURE_THRESHOLD
        assertFalse(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = failures,
                switches = 1,
                switchedAt = switchedAt,
                nowMs = switchedAt + AutoPilotPolicy.FAILOVER_COOLDOWN_MS - 1,
                switching = false,
            )
        )
        assertTrue(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = failures,
                switches = 1,
                switchedAt = switchedAt,
                nowMs = switchedAt + AutoPilotPolicy.FAILOVER_COOLDOWN_MS,
                switching = false,
            )
        )
    }

    @Test
    fun `the round cap stops the switching and a switch already on its way blocks a second`() {
        val failures = AutoPilotPolicy.FAILURE_THRESHOLD
        assertFalse(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = failures,
                switches = AutoPilotPolicy.MAX_SWITCHES_PER_ROUND,
                switchedAt = 0L,
                nowMs = Long.MAX_VALUE / 2,
                switching = false,
            )
        )
        assertFalse(
            AutoPilotPolicy.maySwitch(
                consecutiveFailures = failures,
                switches = 0,
                switchedAt = 0L,
                nowMs = Long.MAX_VALUE / 2,
                switching = true,
            )
        )
    }

    // endregion

    // region rememberedGuid

    private val runnable = { _: String -> true }
    private val exists = { _: String -> true }

    @Test
    fun `nothing is remembered without an entry or with an expired one`() {
        assertNull(
            AutoPilotPolicy.rememberedGuid(
                entry = null,
                nowMs = 100L,
                currentGuid = "a",
                exists = exists,
                runnable = runnable,
            )
        )
        assertNull(
            AutoPilotPolicy.rememberedGuid(
                entry = NetworkMemoryEntry(guid = "b", successAt = 0L),
                nowMs = 100L,
                currentGuid = "a",
                exists = exists,
                runnable = runnable,
            )
        )
    }

    @Test
    fun `the current profile and a profile that is gone or unusable are not switched to`() {
        val proven = NetworkMemoryEntry(guid = "b", successAt = 100L)
        assertNull(
            AutoPilotPolicy.rememberedGuid(
                entry = proven,
                nowMs = 200L,
                currentGuid = "b",
                exists = exists,
                runnable = runnable,
            )
        )
        assertNull(
            AutoPilotPolicy.rememberedGuid(
                entry = proven,
                nowMs = 200L,
                currentGuid = "a",
                exists = { false },
                runnable = runnable,
            )
        )
        assertNull(
            AutoPilotPolicy.rememberedGuid(
                entry = proven,
                nowMs = 200L,
                currentGuid = "a",
                exists = exists,
                runnable = { false },
            )
        )
    }

    @Test
    fun `a proven profile of this network is the one a start takes`() {
        val proven = NetworkMemoryEntry(guid = "b", successAt = 100L)
        assertEquals(
            "b",
            AutoPilotPolicy.rememberedGuid(
                entry = proven,
                nowMs = 200L,
                currentGuid = "a",
                exists = exists,
                runnable = runnable,
            ),
        )
    }

    // endregion

    // region nextFailureCount

    @Test
    fun `failures accumulate and a success clears them`() {
        var count = 0
        count = AutoPilotPolicy.nextFailureCount(count, probeSucceeded = false)
        count = AutoPilotPolicy.nextFailureCount(count, probeSucceeded = false)
        assertEquals(2, count)
        assertEquals(0, AutoPilotPolicy.nextFailureCount(count, probeSucceeded = true))
    }

    @Test
    fun `the threshold is reached by as many failed probes`() {
        var count = 0
        repeat(AutoPilotPolicy.FAILURE_THRESHOLD) {
            count = AutoPilotPolicy.nextFailureCount(count, probeSucceeded = false)
        }
        assertEquals(AutoPilotPolicy.FAILURE_THRESHOLD, count)
    }

    // endregion
}
