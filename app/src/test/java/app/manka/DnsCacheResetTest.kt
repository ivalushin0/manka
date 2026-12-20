package app.manka

import app.manka.core.DnsCachePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsCacheResetTest {
    @Test
    fun parsesOnlyConnectedNetworkAgentsAndDefault() {
        val dump = """
            Active default network: 102
              NetworkAgentInfo{network{102} handle{1} ni{WIFI CONNECTED extra: } created=...
              NetworkAgentInfo{network{104} handle{2} ni{MOBILE[LTE] CONNECTED extra: ims} created=...
              NetworkAgentInfo{network{105} handle{3} ni{MOBILE[LTE] CONNECTED extra: internet.tele2.ru} created=...
              NetworkAgentInfo{network{99} handle{4} ni{WIFI DISCONNECTED extra: } created=...
            Active default network: 102
        """.trimIndent()
        assertEquals(listOf(102, 104, 105), DnsCachePlanner.parseNetIds(dump))
    }

    @Test
    fun defaultNetworkIsKeptWithoutAgentSummary() {
        assertEquals(listOf(7), DnsCachePlanner.parseNetIds("Active default network: 7\nsome unrelated dump"))
        assertTrue(DnsCachePlanner.parseNetIds("nothing here").isEmpty())
        assertTrue(DnsCachePlanner.parseNetIds("Active default network: none").isEmpty())
    }

    @Test
    fun commandsOnlyContainValidatedNumericIds() {
        assertEquals(
            listOf("ndc resolver flushnet 10", "ndc resolver flushnet 102"),
            DnsCachePlanner.commands(listOf(102, 10, 102)),
        )
        assertTrue(DnsCachePlanner.commands(emptyList()).isEmpty())
        var bad = false
        try {
            DnsCachePlanner.commands(listOf(0))
        } catch (_: IllegalArgumentException) {
            bad = true
        }
        assertTrue(bad)
        assertFalse(DnsCachePlanner.validId(-1))
        assertFalse(DnsCachePlanner.validId(100_000))
    }

    @Test
    fun unavailableCommandIsClassifiedAsSafeNoOp() {
        assertTrue(DnsCachePlanner.unavailable(127, "ndc: not found"))
        assertTrue(DnsCachePlanner.unavailable(-1, "su unavailable"))
        assertTrue(DnsCachePlanner.unavailable(0, "500 0 Command not recognized"))
        assertFalse(DnsCachePlanner.unavailable(0, ""))
        assertFalse(DnsCachePlanner.unavailable(0, "200 0 ..."))
    }
}
