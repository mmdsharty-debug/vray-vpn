package com.vray.vpn.network

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Locally persisted manual proxy chains.
 *
 * The JSON parser/serializer are pure so their behavior can be tested
 * without an Android Context.
 */
data class LocalChainSpec(
    val id: String,
    val name: String,
    val customName: Boolean,
    val configIds: List<String>,
    val createdAt: Long,
    val hopSnapshots: List<HopSnapshot> = emptyList()
) {
    data class HopSnapshot(
        val id: String,
        val name: String,
        val country: String
    )
}

class LocalChainStore(context: Context) {

    private val prefs = context.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun load(): List<LocalChainSpec> =
        parse(prefs.getString(KEY_MANUAL_CHAINS, null))

    fun save(records: List<LocalChainSpec>) {
        prefs.edit()
            .putString(KEY_MANUAL_CHAINS, toJson(records))
            .apply()
    }

    /**
     * Replacing a record with the same id is an edit, not a new chain.
     */
    fun upsert(record: LocalChainSpec) {
        save(upsertRecord(load(), record))
    }

    fun delete(id: String) {
        save(deleteRecord(load(), id))
    }

    fun getQuickHopExitId(): String? =
        prefs.getString(KEY_QUICK_HOP_EXIT_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun setQuickHopExitId(id: String?) {
        prefs.edit().apply {
            if (id.isNullOrBlank()) {
                remove(KEY_QUICK_HOP_EXIT_ID)
            } else {
                putString(KEY_QUICK_HOP_EXIT_ID, id.trim())
            }
        }.apply()
    }

    companion object {
        const val PREFS_NAME = "ui_prefs"
        const val KEY_MANUAL_CHAINS = "local_manual_chains_v1"
        const val KEY_QUICK_HOP_EXIT_ID = "pref_quick_hop_exit_id"

        /**
         * Invalid records are skipped individually. One damaged record
         * must not prevent the remaining saved chains from loading.
         */
        fun parse(json: String?): List<LocalChainSpec> {
            if (json.isNullOrBlank()) return emptyList()

            val array = runCatching { JSONArray(json) }.getOrNull()
                ?: return emptyList()

            val records = mutableListOf<LocalChainSpec>()
            val seenIds = mutableSetOf<String>()

            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue

                val id = (item.opt("id") as? String).orEmpty().trim()
                if (!isUuid(id) || id in seenIds) continue

                val name = (item.opt("name") as? String).orEmpty()
                    .takeIf { it.isNotBlank() }
                    ?.take(MAX_NAME_LENGTH)
                    ?: continue

                val configArray = item.optJSONArray("config_ids")
                    ?: continue

                val configIds = (0 until configArray.length()).map { i ->
                    (configArray.opt(i) as? String).orEmpty().trim()
                }

                if (configIds.size !in MIN_HOPS..MAX_HOPS) continue
                if (configIds.any { it.isBlank() }) continue
                if (configIds.distinct().size != configIds.size) continue

                val createdAt = item.optLong("created_at", -1L)
                if (createdAt < 0L) continue

                val snapshots = parseSnapshots(item.optJSONArray("hop_snapshots"))

                // Claim the id only once the record is fully valid, so a
                // malformed record cannot shadow a later valid one.
                seenIds.add(id)
                records.add(
                    LocalChainSpec(
                        id = id,
                        name = name,
                        customName = item.optBoolean("custom_name", false),
                        configIds = configIds,
                        createdAt = createdAt,
                        hopSnapshots = snapshots
                    )
                )
            }

            return records.sortedByDescending { it.createdAt }
        }

        fun toJson(records: List<LocalChainSpec>): String {
            val array = JSONArray()
            records
                .sortedByDescending { it.createdAt }
                .forEach { record ->
                    val configIds = JSONArray().apply {
                        record.configIds.forEach { put(it) }
                    }
                    val snapshots = JSONArray().apply {
                        record.hopSnapshots.forEach { snapshot ->
                            put(
                                JSONObject()
                                    .put("id", snapshot.id)
                                    .put("name", snapshot.name)
                                    .put("country", snapshot.country)
                            )
                        }
                    }

                    array.put(
                        JSONObject()
                            .put("id", record.id)
                            .put("name", record.name.take(MAX_NAME_LENGTH))
                            .put("custom_name", record.customName)
                            .put("config_ids", configIds)
                            .put("created_at", record.createdAt)
                            .put("hop_snapshots", snapshots)
                    )
                }
            return array.toString()
        }

        private fun parseSnapshots(array: JSONArray?): List<LocalChainSpec.HopSnapshot> {
            if (array == null) return emptyList()

            return buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val id = (item.opt("id") as? String).orEmpty().trim()
                    val name = (item.opt("name") as? String).orEmpty().trim()
                    val country = (item.opt("country") as? String).orEmpty().trim()
                    if (id.isBlank() || name.isBlank()) continue
                    add(LocalChainSpec.HopSnapshot(id, name, country))
                }
            }
        }

        private fun isUuid(value: String): Boolean =
            runCatching { UUID.fromString(value) }.isSuccess

        fun newId(): String = UUID.randomUUID().toString()

        internal fun upsertRecord(
            records: List<LocalChainSpec>,
            record: LocalChainSpec
        ): List<LocalChainSpec> {
            val updated = records.toMutableList()
            val index = updated.indexOfFirst { it.id == record.id }
            if (index >= 0) {
                updated[index] = record
            } else {
                updated.add(record)
            }
            return updated.sortedByDescending { it.createdAt }
        }

        internal fun deleteRecord(
            records: List<LocalChainSpec>,
            id: String
        ): List<LocalChainSpec> = records.filterNot { it.id == id }

        const val MIN_HOPS = 2
        const val MAX_HOPS = 5
        const val MAX_NAME_LENGTH = 40
    }
}
