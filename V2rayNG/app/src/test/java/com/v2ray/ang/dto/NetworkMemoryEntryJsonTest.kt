package com.v2ray.ang.dto

import com.v2ray.ang.dto.entities.NetworkMemoryEntry
import com.v2ray.ang.util.JsonUtil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The memory of a network is stored as JSON through MmkvManager, so what the storage writes must
 * read back whole — the daemon writes it and the UI reads it.
 */
class NetworkMemoryEntryJsonTest {

    @Test
    fun `an entry round-trips through the storage format`() {
        val entry = NetworkMemoryEntry(guid = "guid-1", successAt = 1_700_000_000_000L, switches = 3, switchedAt = 1_700_000_600_000L)
        val decoded = JsonUtil.fromJsonSafe(JsonUtil.toJson(entry), NetworkMemoryEntry::class.java)
        assertEquals(entry, decoded)
    }

    @Test
    fun `a record from an earlier version without the switch fields reads with its defaults`() {
        val decoded = JsonUtil.fromJsonSafe(
            """{"guid":"guid-2","successAt":42}""",
            NetworkMemoryEntry::class.java,
        )
        assertEquals(NetworkMemoryEntry(guid = "guid-2", successAt = 42L), decoded)
    }
}
