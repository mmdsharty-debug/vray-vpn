package com.vray.vpn

import com.vray.vpn.network.VpnNode
import com.vray.vpn.network.CatalogBatch
import com.vray.vpn.network.CatalogInputs
import org.junit.Assert.*
import org.junit.Test

class ServerLibraryTest {
    private val a = VpnNode("a", "كيش‌١۲", "IR", "trojan", "{}", modes = listOf("Music", "ai"))
    private val b = VpnNode("b", "Music Berlin", "DE", "vless", "{}", modes = listOf("ai"))
    private val c = VpnNode("c", "Vienna", "AT", "vless", "{}", modes = listOf("music"))
    private val chain = a.copy(id = "chain", isChain = true)
    private val list = listOf(a,b,c,chain)
    private val groups = ManualGroup.parse(org.json.JSONArray("""[
        {"id":"music","title":"موسیقی","config_ids":["a","c"]},
        {"id":"ai","title":"هوش مصنوعی","config_ids":["a","b"]}
    ]""")).associateBy { it.id }

    private fun rows(text: String = "", slug: String? = null, pins: Set<String> = emptySet()) =
        ServerLibrary.manualRows(list, pins, text, slug?.let { groups[it]?.ids.orEmpty() }).map { it.id }

    @Test fun exactPanelMembershipEvenWhenNameMatches() {
        assertEquals(listOf("a","c"), rows(slug = "music"))
        assertEquals(listOf("a","b"), rows(slug = "ai"))
        assertTrue(rows("Berlin","music",setOf("b")).isEmpty())
        assertTrue(rows(slug = "mus").isEmpty())
    }

    @Test fun combinedWordsAndPersianNormalization() {
        assertEquals(listOf("a"), rows(" 12   کیش "))
        assertEquals(listOf("a"), rows("TROJAN  کیش", "music"))
        assertEquals(listOf("b"), rows("آلمان   VLess"))
        assertEquals(listOf("c"), rows("AT   vienna", "music"))
        assertEquals(listOf("a","b","c"), rows("  "))
    }

    @Test fun stablePinsAndHiddenChains() {
        assertEquals(listOf("b","c","a"), rows(pins = setOf("c","chain","b","stale")))
        assertEquals(listOf("c","a"), rows(slug = "music", pins = setOf("c","b")))
        assertEquals(listOf("a","b","c"), rows())
    }

    @Test fun favoritesTrackIdsAcrossRefreshes() {
        assertEquals(listOf(a,c), ServerLibrary.members(list,setOf("c","a","deleted","chain")))
        val updated = a.copy(name = "New name")
        assertEquals(listOf(updated), ServerLibrary.members(listOf(b,updated),setOf("a","c")))
        assertTrue(ServerLibrary.members(list,emptySet()).isEmpty())
    }

    @Test fun panelAssignmentThroughAndroidCatalog() {
        // Disposable local backend response after selecting music in the config editor.
        val payload = javaClass.getResourceAsStream("/test_catalog.json")!!.bufferedReader().use { it.readText() }
        val catalog = CatalogBatch(null).parse(CatalogInputs(payload, true, false)).catalog
        val node = catalog.panelNodes.single()
        assertEquals(listOf("music"), node.modes)
        assertEquals("Gateway", ServerLibrary.manualRows(catalog.panelNodes,emptySet(),"DE",setOf(node.id)).single().name)
        assertTrue(ServerLibrary.manualRows(catalog.panelNodes,emptySet(),"",emptySet()).isEmpty())
    }
}
