package com.vray.vpn

import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.VrayVpnOrchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrayVpnOrchestratorChainTest {

    private fun node(
        id: String,
        smartOk: Boolean = true,
        isChain: Boolean = false,
        chainHopEligible: Boolean = true
    ) = VpnNode(
        id = id,
        name = id,
        countryCode = "DE",
        protocol = "VLESS",
        xrayJsonConfig = "{}",
        smartOk = smartOk,
        isChain = isChain,
        chainHopEligible = chainHopEligible
    )

    @Test
    fun quickHopCandidates_excludesExitAndIneligibleNodes() {
        val nodes = listOf(
            node("exit"),
            node("eligible"),
            node("smart-disabled", smartOk = false),
            node("chain", isChain = true),
            node("not-chain-compatible", chainHopEligible = false)
        )

        val candidates = VrayVpnOrchestrator.quickHopCandidates(nodes, "exit")

        assertEquals(listOf("eligible"), candidates.map { it.id })
    }

    @Test
    fun quickHopCandidates_doesNotChangeInputOrder() {
        val nodes = listOf(
            node("first"),
            node("second"),
            node("third")
        )

        val candidates = VrayVpnOrchestrator.quickHopCandidates(nodes, "none")

        assertEquals(
            listOf("first", "second", "third"),
            candidates.map { it.id }
        )
    }

    @Test
    fun buildChainNode_rejectsOneHopAndMoreThanFiveHops() {
        val singles = (1..6).associate { index ->
            "n$index" to node("n$index")
        }

        assertNull(
            VrayVpnOrchestrator.buildChainNode(
                id = "chain:test",
                name = "test",
                hopIds = listOf("n1"),
                singlesById = singles,
                rawById = emptyMap(),
                bypassIran = true,
                autoFragment = false
            )
        )

        assertNull(
            VrayVpnOrchestrator.buildChainNode(
                id = "chain:test",
                name = "test",
                hopIds = (1..6).map { "n$it" },
                singlesById = singles,
                rawById = emptyMap(),
                bypassIran = true,
                autoFragment = false
            )
        )
    }

    @Test
    fun buildChainNode_rejectsDuplicateOrMissingHops() {
        val singles = mapOf(
            "a" to node("a"),
            "b" to node("b")
        )
        val raw = mapOf(
            "a" to ("vless://a" to "uri"),
            "b" to ("vless://b" to "uri")
        )

        val duplicate = VrayVpnOrchestrator.buildChainNode(
            id = "chain:test",
            name = "test",
            hopIds = listOf("a", "a"),
            singlesById = singles,
            rawById = raw,
            bypassIran = true,
            autoFragment = false
        )
        val missing = VrayVpnOrchestrator.buildChainNode(
            id = "chain:test",
            name = "test",
            hopIds = listOf("a", "missing"),
            singlesById = singles,
            rawById = raw,
            bypassIran = true,
            autoFragment = false
        )

        assertNull(duplicate)
        assertNull(missing)
    }

    @Test
    fun buildChainNode_manualModeRejectsIneligibleHop() {
        val singles = mapOf(
            "a" to node("a", chainHopEligible = true),
            "b" to node("b", chainHopEligible = false)
        )
        val raw = mapOf(
            "a" to ("vless://a" to "uri"),
            "b" to ("vless://b" to "uri")
        )

        val result = VrayVpnOrchestrator.buildChainNode(
            id = "chain:local:test",
            name = "manual",
            hopIds = listOf("a", "b"),
            singlesById = singles,
            rawById = raw,
            bypassIran = true,
            autoFragment = false,
            requireHopEligibility = true
        )

        assertNull(result)
    }

    @Test
    fun singleNodeDefaultsRemainSafe() {
        val single = VpnNode(
            id = "single",
            name = "single",
            countryCode = "DE",
            protocol = "VLESS",
            xrayJsonConfig = "{}"
        )

        assertFalse(single.isChain)
        assertTrue(single.chainHopIds.isEmpty())
        assertTrue(single.chainHopFlags.isEmpty())
        assertFalse(single.chainHopEligible)
    }
}
