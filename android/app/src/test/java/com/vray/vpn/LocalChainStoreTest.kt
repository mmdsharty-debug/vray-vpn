package com.vray.vpn

import com.vray.vpn.network.LocalChainSpec
import com.vray.vpn.network.LocalChainStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class LocalChainStoreTest {

    private fun record(
        id: String = "00000000-0000-0000-0000-000000000001",
        name: String = "آلمان ← فرانسه",
        customName: Boolean = false,
        configIds: List<String> = listOf("entry", "exit"),
        createdAt: Long = 100L,
        snapshots: List<LocalChainSpec.HopSnapshot> = emptyList()
    ) = LocalChainSpec(
        id = id,
        name = name,
        customName = customName,
        configIds = configIds,
        createdAt = createdAt,
        hopSnapshots = snapshots
    )

    @Test
    fun parseAndSerialize_roundTripsTwoHopAndFiveHopChains() {
        val twoHop = record()
        val fiveHop = record(
            id = "00000000-0000-0000-0000-000000000002",
            configIds = listOf("a", "b", "c", "d", "e"),
            createdAt = 200L
        )

        val parsed = LocalChainStore.parse(
            LocalChainStore.toJson(listOf(twoHop, fiveHop))
        )

        assertEquals(listOf(fiveHop, twoHop), parsed)
    }

    @Test
    fun parse_preservesCustomNameAndHopSnapshots() {
        val source = record(
            customName = true,
            name = "مسیر اختصاصی",
            snapshots = listOf(
                LocalChainSpec.HopSnapshot("entry", "سرور آلمان", "DE"),
                LocalChainSpec.HopSnapshot("exit", "سرور فرانسه", "FR")
            )
        )

        val parsed = LocalChainStore.parse(LocalChainStore.toJson(listOf(source)))

        assertEquals(1, parsed.size)
        assertTrue(parsed.single().customName)
        assertEquals("مسیر اختصاصی", parsed.single().name)
        assertEquals(source.hopSnapshots, parsed.single().hopSnapshots)
    }

    @Test
    fun parse_truncatesNamesToFortyCharacters() {
        val longName = "الف".repeat(55)
        val json = JSONArray().put(
            JSONObject()
                .put("id", "00000000-0000-0000-0000-000000000001")
                .put("name", longName)
                .put("custom_name", true)
                .put("config_ids", JSONArray(listOf("a", "b")))
                .put("created_at", 1L)
        ).toString()

        val parsed = LocalChainStore.parse(json)

        assertEquals(1, parsed.size)
        assertEquals(40, parsed.single().name.length)
    }

    @Test
    fun parse_sortsNewestFirst() {
        val oldest = record(
            id = "00000000-0000-0000-0000-000000000001",
            createdAt = 10L
        )
        val newest = record(
            id = "00000000-0000-0000-0000-000000000002",
            createdAt = 30L
        )
        val middle = record(
            id = "00000000-0000-0000-0000-000000000003",
            createdAt = 20L
        )

        val parsed = LocalChainStore.parse(
            LocalChainStore.toJson(listOf(oldest, newest, middle))
        )

        assertEquals(
            listOf(newest.id, middle.id, oldest.id),
            parsed.map { it.id }
        )
    }

    @Test
    fun parse_malformedJsonReturnsEmptyList() {
        assertTrue(LocalChainStore.parse("{not-json").isEmpty())
        assertTrue(LocalChainStore.parse(null).isEmpty())
        assertTrue(LocalChainStore.parse("").isEmpty())
    }

    @Test
    fun parse_skipsInvalidHopCountsBlankAndDuplicateHops() {
        val valid = record(
            id = "00000000-0000-0000-0000-000000000001",
            configIds = listOf("a", "b")
        )
        val invalidOneHop = record(
            id = "00000000-0000-0000-0000-000000000002",
            configIds = listOf("a")
        )
        val invalidSixHops = record(
            id = "00000000-0000-0000-0000-000000000003",
            configIds = listOf("a", "b", "c", "d", "e", "f")
        )
        val duplicateHops = record(
            id = "00000000-0000-0000-0000-000000000004",
            configIds = listOf("a", "a")
        )
        val blankHop = record(
            id = "00000000-0000-0000-0000-000000000005",
            configIds = listOf("a", " ")
        )

        val parsed = LocalChainStore.parse(
            LocalChainStore.toJson(
                listOf(valid, invalidOneHop, invalidSixHops, duplicateHops, blankHop)
            )
        )

        assertEquals(listOf(valid.id), parsed.map { it.id })
    }

    @Test
    fun parse_skipsMalformedRecordsWithoutDiscardingValidOnes() {
        val valid = record()
        val json = JSONArray()
            .put(JSONObject().put("id", "not-a-uuid"))
            .put(JSONObject().put("id", valid.id).put("name", "missing config_ids"))
            .put(JSONObject().put("broken", true))
            .put(JSONObject(LocalChainStore.toJson(listOf(valid)).let {
                JSONArray(it).getJSONObject(0).toString()
            }))
            .toString()

        val parsed = LocalChainStore.parse(json)

        assertEquals(listOf(valid.id), parsed.map { it.id })
    }

    @Test
    fun parse_duplicateRecordIdsKeepOnlyFirstValidRecord() {
        val first = record(name = "اول", createdAt = 10L)
        val duplicate = record(name = "دوم", createdAt = 20L)

        val parsed = LocalChainStore.parse(
            LocalChainStore.toJson(listOf(first, duplicate))
        )

        // toJson serializes newest-first, so the first valid record parse
        // sees (and keeps) is the newer one.
        assertEquals(1, parsed.size)
        assertEquals("دوم", parsed.single().name)
    }

    @Test
    fun upsertRecord_editReplacesRecordWithoutChangingItsId() {
        val original = record(name = "نام قبلی", createdAt = 100L)
        val edited = original.copy(
            name = "نام جدید",
            customName = true,
            createdAt = 200L
        )

        val updated = LocalChainStore.upsertRecord(listOf(original), edited)

        assertEquals(1, updated.size)
        assertEquals(original.id, updated.single().id)
        assertEquals("نام جدید", updated.single().name)
        assertTrue(updated.single().customName)
    }

    @Test
    fun upsertRecord_newRecordsReceiveDistinctGeneratedIds() {
        val firstId = LocalChainStore.newId()
        val secondId = LocalChainStore.newId()

        assertTrue(firstId.isNotBlank())
        assertTrue(secondId.isNotBlank())
        assertFalse(firstId == secondId)
    }

    @Test
    fun deleteRecord_removesOnlyMatchingRecord() {
        val first = record(
            id = "00000000-0000-0000-0000-000000000001"
        )
        val second = record(
            id = "00000000-0000-0000-0000-000000000002"
        )

        val remaining = LocalChainStore.deleteRecord(
            listOf(first, second),
            first.id
        )

        assertEquals(listOf(second), remaining)
    }

    @Test
    fun toJson_writesExpectedStorageKeys() {
        val json = JSONArray(LocalChainStore.toJson(listOf(record())))
        val item = json.getJSONObject(0)

        assertTrue(item.has("id"))
        assertTrue(item.has("name"))
        assertTrue(item.has("custom_name"))
        assertTrue(item.has("config_ids"))
        assertTrue(item.has("created_at"))
        assertTrue(item.has("hop_snapshots"))
        assertFalse(item.getBoolean("custom_name"))
    }
}
