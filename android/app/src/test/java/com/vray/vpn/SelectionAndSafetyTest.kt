package com.vray.vpn

import com.vray.vpn.network.VpnNode
import com.vray.vpn.service.NativeExitDetails
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class SelectionAndSafetyTest {
    private fun server(id: String, title: String, delay: Long, country: String = "US") =
        VpnNode(id, title, country, "vless", "{}", measuredDelayMs = delay, modes = listOf("gaming"))
    private val rows = listOf(
        server("a", "Berlin", 215, "DE"), server("b", "Amsterdam", 25, "NL"),
        server("c", "Zero", -1), server("d", "Contra", 25)
    )
    private fun ordered(order: ManualOrder, pins: Set<String> = emptySet()) =
        ServerLibrary.manualRows(rows, pins, "", null, order).map { it.id }

    @Test fun explicitMembershipIgnoresLegacyModesAndInvalidRows() {
        val groups = ManualGroup.parse(JSONArray("""[
            {"id":"a","title":"ویژه","config_ids":["a",null,"d","d"],"sort_order":9},
            {"id":"b","title":"اول","config_ids":["d"],"sort_order":1},
            {"id":"c","title":"همه","config_ids":["c"]},
            {"id":"d","title":"خالی","config_ids":[]},null]"""))
        assertEquals(listOf("b", "a"), groups.map { it.id })
        assertEquals(setOf("a", "d"), groups[1].ids)
        assertEquals(listOf(rows[3]), ServerLibrary.manualRows(rows,setOf("b"),"CON",groups[1].ids))
        assertTrue(ManualGroup.parse(null).isEmpty())
        assertTrue(ManualGroup.parse(JSONArray()).isEmpty())
    }

    @Test fun pingSortIsStableAndPutsFailuresLastInBothDirections() {
        assertEquals(listOf("b","d","a","c"),ordered(ManualOrder.LOW))
        assertEquals(listOf("a","b","d","c"),ordered(ManualOrder.HIGH))
        assertEquals(listOf("a","c","b","d"),ordered(ManualOrder.LOW,setOf("a","c")))
        assertEquals(listOf("b","a","d","c"),ordered(ManualOrder.HIGH,setOf("b")))
    }

    @Test fun namesPanelOrderAndFallback() {
        assertEquals(listOf("b","a","d","c"), ordered(ManualOrder.ASC))
        assertEquals(listOf("c","d","a","b"), ordered(ManualOrder.DESC))
        assertEquals(listOf("a","b","c","d"), ordered(ManualOrder.PANEL))
        assertEquals(ordered(ManualOrder.COUNTRY).indexOf("c")+1, ordered(ManualOrder.COUNTRY).indexOf("d"))
        assertEquals(ManualOrder.LOW, ManualOrder.restore("broken"))
    }

    @Test fun liveSamplesReadOnlyOncePerResult() {
        var count = 0
        val result = ServerLibrary.manualRows(rows,emptySet(),"",null, ManualOrder.LOW) {
            count++
            if (it.id == "d") 12L else null
        }
        assertEquals(4, count)
        assertEquals("d", result.first().id)
    }

    @Test fun lightModeDefaultsIncludeBothA32ModelsAndLimitsMemoryConstrainedDevices() {
        listOf("SM-A315F","sm-a325f","SM-A326B").forEach {
            assertTrue(NativePolicy.automatic(it,false,8L shl 30))
        }
        assertTrue(NativePolicy.automatic("generic",false,4L shl 30))
        assertTrue(NativePolicy.automatic("generic",true,0))
        assertFalse(NativePolicy.automatic("SM-S921B",false,8L shl 30))
        assertFalse(NativePolicy.automatic("generic",false,0))
        assertEquals(2,NativePolicy.MAX_LIGHT_PROBES)
    }

    @Test fun restrictedSmartPoolNeverAdmitsManualOnlyOrChain() {
        val mixed = rows + rows.first().copy(id="e",smartOk=false) + rows.first().copy(id="f",isChain=true)
        assertEquals(listOf("b","d","a"), NativePolicy.verifiedRank(mixed).map { it.id })
        assertEquals(listOf("a","c","d"), NativePolicy.standby(mixed + mixed, "b").map { it.id })
        assertEquals(4, NativePolicy.standby((1..100).map { server(it.toString(),"demo",123L) }, "absent").size)
    }

    private fun block(k: Int, data: ByteArray): ByteArray {
        val tag = (k shl 3) or 2
        val prefix = if (tag < 128) byteArrayOf(tag.toByte()) else byteArrayOf(tag.toByte(), 1)
        require(data.size < 128)
        return prefix + byteArrayOf(data.size.toByte()) + data
    }
    private fun num(k: Int, x: Int) = byteArrayOf((k shl 3).toByte(),x.toByte())
    private fun thread(tid: Int, file: String) =
        block(16, num(1,tid) + block(2, block(4, block(6, file.toByteArray()))))

    @Test fun tombstoneOnlyIncludesKnownLibrariesOfCrashingThread() {
        val data = block(14, "sensitive message".toByteArray()) + num(6, 4) +
            block(10,num(1,11)) + thread(1,"/secret/path/libgojni.so") +
            thread(4,"/private/name/libhev-socks5-tunnel.so")
        assertEquals("SIGSEGV · libhev-socks5-tunnel.so",NativeExitDetails.summary(data.inputStream()))
        val unknown = num(6,2) + thread(2,"/data/private/secret.so")
        assertNull(NativeExitDetails.summary(unknown.inputStream()))
        assertNull(NativeExitDetails.summary(byteArrayOf(-1,-1).inputStream()))
    }

    @Test fun tombstoneUsesSignalEvenWithoutFrames() {
        assertEquals("SIGABRT",NativeExitDetails.summary(block(10,num(1,6)).inputStream()))
        assertNull(NativeExitDetails.summary(ByteArray(0).inputStream()))
    }
}
