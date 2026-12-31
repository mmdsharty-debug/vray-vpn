package com.vray.vpn

import com.vray.vpn.network.VrayVpnOrchestrator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Chain-flag payload parsing and effective-flag resolution
 *  (Ember, chain flags 1.9.75). */
class VrayVpnOrchestratorTest {

    @Test
    fun parseChainHopFlags_missingFieldReturnsEmptyList() {
        assertEquals(
            emptyList<String>(),
            VrayVpnOrchestrator.parseChainHopFlags(JSONObject("{}"), 3)
        )
    }

    @Test
    fun parseChainHopFlags_preservesPositionsIncludingEmptyEntries() {
        val item = JSONObject("""{"flags":["🔥","","🇩🇪"]}""")
        assertEquals(
            listOf("🔥", "", "🇩🇪"),
            VrayVpnOrchestrator.parseChainHopFlags(item, 3)
        )
    }

    @Test
    fun parseChainHopFlags_nonStringEntriesBecomeEmptyAtTheirIndex() {
        val item = JSONObject("""{"flags":["🔥",7,true]}""")
        assertEquals(
            listOf("🔥", "", ""),
            VrayVpnOrchestrator.parseChainHopFlags(item, 3)
        )
    }

    @Test
    fun parseChainHopFlags_extraEntriesIgnoredAndShortArraysPreserved() {
        val long = JSONObject("""{"flags":["🔥","❤️","🇩🇪","☀️"]}""")
        assertEquals(
            listOf("🔥", "❤️"),
            VrayVpnOrchestrator.parseChainHopFlags(long, 2)
        )
        val short = JSONObject("""{"flags":["🔥"]}""")
        assertEquals(
            listOf("🔥"),
            VrayVpnOrchestrator.parseChainHopFlags(short, 3)
        )
    }

    @Test
    fun effectiveChainHopFlag_manualTrimmedWinsOtherwiseDerived() {
        val manuals = listOf(" 🔥 ", "  ", "🇩🇪")
        assertEquals(
            "🔥",
            VrayVpnOrchestrator.effectiveChainHopFlag(manuals, 0, "🌐")
        )
        assertEquals(
            "🌐",
            VrayVpnOrchestrator.effectiveChainHopFlag(manuals, 1, "🌐")
        )
        assertEquals(
            "🇩🇪",
            VrayVpnOrchestrator.effectiveChainHopFlag(manuals, 2, "🌐")
        )
        // Out-of-range index (short/missing array) falls back per-hop.
        assertEquals(
            "🌐",
            VrayVpnOrchestrator.effectiveChainHopFlag(manuals, 9, "🌐")
        )
        assertEquals(
            "🌐",
            VrayVpnOrchestrator.effectiveChainHopFlag(emptyList(), 0, "🌐")
        )
    }
}
