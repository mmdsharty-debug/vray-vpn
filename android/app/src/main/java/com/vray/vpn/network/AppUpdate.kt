package com.vray.vpn.network

import org.json.JSONObject

/**
 * App-update / announcement data carried in the SAME encrypted payload
 * as the config list (backend `app_settings`, edited from the admin
 * panel's settings card):
 *
 *   min_required_version: String   — oldest app version still allowed
 *   force_update:         Boolean  — when true the update dialog
 *                                    cannot be dismissed
 *   store_url:            String   — download link for the new APK
 *   latest_version:       String?  — newest published version;
 *                                    absent = min_required_version
 *   popup_only_for_older_versions: Boolean — when true, the free-text
 *                                   announcement is only shown to users
 *                                   below the effective latest version
 *   popup:                {title, message} | null — free announcement
 *
 * Pure logic (no Android dependencies beyond org.json) so it can be
 * unit-tested on the JVM. Added in 1.9.17 at the owner's request: until
 * now the backend sent these fields and the panel edited them, but the
 * app never read them, so no user ever saw an update prompt.
 */
data class AppUpdateInfo(
    val minRequiredVersion: String?,
    val forceUpdate: Boolean,
    val storeUrl: String?,
    val popupTitle: String?,
    val popupMessage: String?,
    // New 1.9.50 fields: latestVersion absent = min (old payload),
    // popupOnlyForOlderVersions absent = legacy behaviour (version-blind
    // popup). The `true` here is the default for NEW data; a missing key
    // in an old payload/prefs parses as false (see parse / orchestrator).
    val latestVersion: String? = null,
    val popupOnlyForOlderVersions: Boolean = true
) {
    val hasPopup: Boolean
        get() = popupTitle != null || popupMessage != null

    /** Identity of the current announcement; the UI shows each unique
     *  popup only once and re-shows it when the content changes. */
    val popupKey: String
        get() = listOf(popupTitle, popupMessage, storeUrl)
            .joinToString("|") { it ?: "" }
}

/** org.json returns the literal string "null" for JSON null values via
 *  optString on some paths — never let that reach the UI as text. */
private fun blankToNull(s: String?): String? =
    s?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

fun parseAppUpdateInfo(plainJson: String): AppUpdateInfo {
    val root = runCatching { JSONObject(plainJson) }.getOrNull()
        ?: return AppUpdateInfo(null, false, null, null, null)
    return parseAppUpdateInfo(root)
}

internal fun parseAppUpdateInfo(root: JSONObject): AppUpdateInfo {
    val popup = root.optJSONObject("popup")
    return AppUpdateInfo(
        minRequiredVersion = blankToNull(root.optString("min_required_version", "")),
        forceUpdate = root.optBoolean("force_update", false),
        storeUrl = blankToNull(root.optString("store_url", "")),
        popupTitle = blankToNull(popup?.optString("title", "")),
        popupMessage = blankToNull(popup?.optString("message", "")),
        latestVersion = blankToNull(root.optString("latest_version", "")),
        // Missing key in an old payload means "off" (= legacy version-blind
        // popup); "default true" is the default for new data (data class
        // default, DB DEFAULT TRUE, checked panel checkbox).
        popupOnlyForOlderVersions = root.optBoolean("popup_only_for_older_versions", false)
    )
}

/**
 * Numeric dotted-version comparison ("1.9.9" < "1.9.16" — segments are
 * compared as numbers, not text). Missing segments count as 0, and a
 * segment's non-digit suffix is ignored ("16-beta" compares as 16).
 */
fun compareVersions(a: String, b: String): Int {
    val pa = a.trim().split('.')
    val pb = b.trim().split('.')
    for (i in 0 until maxOf(pa.size, pb.size)) {
        // Skip a non-numeric prefix ("v1.9.6" from the panel) before reading
        // the digits: takeWhile alone made "v1" compare as 0, so the running
        // build looked newer than the minimum and the update gate never fired.
        val na = pa.getOrNull(i)?.dropWhile { !it.isDigit() }?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
        val nb = pb.getOrNull(i)?.dropWhile { !it.isDigit() }?.takeWhile { it.isDigit() }?.toIntOrNull() ?: 0
        if (na != nb) return na.compareTo(nb)
    }
    return 0
}

/** The newest published version the update dialog points at: the
 *  panel's latest_version, or min_required_version when latest is
 *  absent (old payloads: latest absent means latest = min). */
fun effectiveLatestVersion(info: AppUpdateInfo): String? =
    info.latestVersion ?: info.minRequiredVersion

/**
 * The update dialog is shown when there is somewhere to send the
 * user (a download link) AND the running build is below the newest
 * published version — or below the forced floor (an admin
 * misconfiguration with min > latest must not silently lose the
 * forced update).
 */
fun isUpdateRequired(currentVersion: String, info: AppUpdateInfo): Boolean {
    if (info.storeUrl == null) return false
    val latest = effectiveLatestVersion(info)
    return (latest != null && compareVersions(currentVersion, latest) < 0) ||
        (info.minRequiredVersion != null && compareVersions(currentVersion, info.minRequiredVersion) < 0)
}

/**
 * Forced (non-dismissable) update: below the panel's floor version
 * with the force toggle on. min absent means not forced.
 */
fun isForcedUpdate(currentVersion: String, info: AppUpdateInfo): Boolean {
    val min = info.minRequiredVersion ?: return false
    return info.forceUpdate && compareVersions(currentVersion, min) < 0
}

/**
 * Should the free-text popup be shown (given it was not shown for this
 * content yet)? When popupOnlyForOlderVersions is on, only users
 * below the effective latest version see it; when it is off, the old
 * behaviour is kept (once per unique content, for everyone). Without
 * any reference version the restricted popup has nothing to compare
 * against, so it is not shown.
 */
fun shouldShowPopup(currentVersion: String, info: AppUpdateInfo): Boolean {
    if (!info.hasPopup) return false
    if (!info.popupOnlyForOlderVersions) return true
    val latest = effectiveLatestVersion(info) ?: return false
    return compareVersions(currentVersion, latest) < 0
}