package com.vray.vpn.network

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class NodeCatalogTest {
    private val inputs = CatalogInputs(
        """{"configs":[
            {"id":"a","name":"Aa","data":"vless://11111111-1111-4111-8111-111111111111@first.example:443"},
            {"id":"b","data":"vless://22222222-2222-4222-8222-222222222222@exit.example:443"}
        ],"chains":[{"id":"ab","config_ids":["a","b"]}]}""", true, false
    )
    private val record = LocalChainSpec(
        "11111111-aaaa-4111-8111-111111111111", "Aa", true, listOf("a", "b"), 42
    )

    private fun local(spec: LocalChainSpec = record) = LocalChainStore.toJson(listOf(spec))

    @Test
    fun concurrentIdenticalResponsesShareTheConversion() {
        val batch = CatalogBatch(null)
        val workers = Executors.newFixedThreadPool(4)
        try {
            val parsed = workers.invokeAll(List(12) { Callable { batch.parse(inputs) } }).map { it.get() }
            assertEquals(3, parsed.first().catalog.panelNodes.size)
            parsed.forEach { assertSame(parsed.first(), it) }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun lateResponseCannotReplaceTheWinningInputs() {
        val batch = CatalogBatch(null)
        val winner = batch.parse(inputs).catalog
        val late = batch.parse(inputs.copy(payload = inputs.payload.replace("first.example", "other.example")))
        val chain = winner.buildCustomChainNode("test", "test", record.configIds)!!
        assertTrue(chain.xrayJsonConfig.contains("first.example"))
        assertFalse(chain.xrayJsonConfig.contains("other.example"))
        assertTrue(late.catalog.panelNodes.first().xrayJsonConfig.contains("other.example"))
    }

    @Test
    fun equalHashesAndDifferentFlagsCannotHitTheSameCacheEntry() {
        val winner = CatalogBatch(null).parse(inputs).catalog
        val batch = CatalogBatch(winner)
        assertSame(winner, batch.parse(inputs).catalog)
        val collision = inputs.copy(payload = inputs.payload.replace("Aa", "BB"))
        assertEquals(inputs.hashCode(), collision.hashCode())
        assertEquals("BB", batch.parse(collision).catalog.panelNodes.first().name)
        assertNotSame(winner, batch.parse(inputs.copy(autoFragment = true)).catalog)
        assertNotSame(winner, batch.parse(inputs.copy(bypassIran = false)).catalog)
    }

    @Test
    fun localEditsReuseTheCatalogAndOnlyRebuildChangedPaths() {
        val catalog = CatalogBatch(null).parse(inputs).catalog
        val start = NodeSnapshot(catalog).withLocalChains(local())
        assertEquals(4, start.nodes.size)
        assertSame(start, start.withLocalChains(local()))
        val rename = local(record.copy(name = "BB"))
        assertEquals(local().hashCode(), rename.hashCode())
        val renamed = start.withLocalChains(rename)
        assertEquals("BB", renamed.nodes.last().name)
        assertSame(start.nodes.last().xrayJsonConfig, renamed.nodes.last().xrayJsonConfig)
        val reverse = renamed.withLocalChains(local(record.copy(configIds = listOf("b", "a"))))
        assertEquals("a", reverse.nodes.last().reportingConfigId)
        catalog.panelNodes.forEachIndexed { index, node -> assertSame(node, reverse.nodes[index]) }
        assertEquals(catalog.panelNodes, reverse.withLocalChains("[]").nodes)
        assertEquals(catalog.panelNodes, reverse.withLocalChains(local(record.copy(configIds = listOf("b", "missing")))).nodes)
    }

    @Test
    fun aLateSweepCannotRestoreDeletedChainsOrPaintChangedPaths() {
        val catalog = CatalogBatch(null).parse(inputs).catalog
        val snap = NodeSnapshot(catalog).withLocalChains(local())
        val measured = snap.nodes.map { it.copy(measuredDelayMs = 41L) }
        val renamed = snap.withLocalChains(local(record.copy(name = "New")))
        val same = mergeLocalChains(measured, renamed.nodes)
        assertEquals("New", same.last().name)
        assertEquals(41L, same.last().measuredDelayMs)
        val changed = snap.withLocalChains(local(record.copy(configIds = listOf("b", "a"))))
        assertEquals(-1L, mergeLocalChains(measured, changed.nodes).last().measuredDelayMs)
        assertEquals(measured.dropLast(1), mergeLocalChains(measured, catalog.panelNodes))
    }

    @Test
    fun malformedRecordsAndDuplicateServerIdsAreSkipped() {
        val broken = local().replace("\"Aa\"", "null")
        assertTrue(LocalChainStore.parse(broken).isEmpty())
        assertTrue(LocalChainStore.parse(local().replace("\"b\"", "123")).isEmpty())
        val dup = inputs.copy(payload = inputs.payload.replace("\"id\":\"b\"", "\"id\":\"a\""))
        assertEquals("Aa", CatalogBatch(null).parse(dup).catalog.panelNodes.single().name)
    }
}
