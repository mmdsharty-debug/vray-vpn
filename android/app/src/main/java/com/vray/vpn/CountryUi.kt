package com.vray.vpn

import com.vray.vpn.network.VpnNode
import java.util.Locale

/**
 * Declarative definition of a server category/mode (e.g. Gaming, Streaming)
 * shown alongside countries in the "مناطق و حالت‌ها" list.
 * Adding a new category only requires appending one entry to [ServerCategories.ALL].
 */
data class ServerCategory(
    val id: String,
    val titleFa: String,
    val icon: String,
    val keywords: List<String>,
    val imageData: String = "",
    val subtitle: String = "",
    val accent: String = "",
    val iconShape: String = "rounded",
    val sortOrder: Int? = null
) {
    private val normalizedKeywords: List<String> by lazy {
        keywords.map { normalizeText(it) }
    }

    fun matches(node: VpnNode): Boolean =
        node.modes.any { it.equals(id.removePrefix("cat_"), ignoreCase = true) } ||
            matchesName(node.name)

    fun matchesName(name: String): Boolean {
        val normalized = normalizeText(name)
        return normalizedKeywords.any { normalized.contains(it) }
    }

    private companion object {
        fun normalizeText(text: String): String = text
            .lowercase(Locale.ROOT)
            .replace('\u064A', '\u06CC')
            .replace('\u0643', '\u06A9')
            .replace('\u200C', ' ')
    }
}

/**
 * Single source of truth for all declarative mode/category definitions.
 * Categories with zero matching nodes are omitted automatically in the UI.
 */
object ServerCategories {
    /** Panel-defined modes from the last sync payload (slug/title/icon),
     *  persisted by the orchestrator. Merged over the built-ins so the
     *  admin can add e.g. a YouTube mode without an app update. */
    @Volatile
    var panelModes: List<ServerCategory> = emptyList()

    val ALL: List<ServerCategory>
        get() {
            val panel = panelModes
            if (panel.isEmpty()) return BUILTIN
            val panelIds = panel.map { it.id }.toSet()
            return panel + BUILTIN.filter { it.id !in panelIds }
        }

    private val BUILTIN: List<ServerCategory> = listOf(
        ServerCategory(
            id = "cat_gaming",
            titleFa = "گیمینگ",
            icon = "🎮",
            keywords = listOf(
                "game", "gaming", "گیم", "بازی",
                "pubg", "پابجی", "valorant", "fortnite", "فورتنایت",
                "warzone", "وارزون", "کالاف"
            )
        ),
        ServerCategory(
            id = "cat_streaming",
            titleFa = "استریم",
            icon = "🎬",
            keywords = listOf(
                "stream", "streaming", "استریم",
                "netflix", "نتفلیکس", "youtube", "یوتیوب",
                "spotify", "اسپاتیفای", "twitch", "توییچ",
                "disney", "hulu", "فیلم"
            )
        ),
        ServerCategory(
            id = "cat_ai",
            titleFa = "هوش مصنوعی",
            icon = "🤖",
            keywords = listOf(
                "chatgpt", "openai", "claude", "gemini", "copilot", "هوش مصنوعی"
            )
        ),
        ServerCategory(
            id = "cat_trade",
            titleFa = "ترید",
            icon = "📈",
            keywords = listOf(
                "trade", "trading", "binance", "bybit", "ترید", "بایننس"
            )
        )
    )

    fun findById(id: String?): ServerCategory? =
        if (id == null) null else ALL.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    fun matchingNodes(category: ServerCategory, nodes: List<VpnNode>): List<VpnNode> =
        nodes.filter { !it.isChain && category.matches(it) }
}

/**
 * Country and category display helpers for the region/category and manual server lists:
 * a flag emoji built from the ISO country code (regional indicator
 * symbols, so ANY code the panel sends renders a real flag) or category icon,
 * and a Persian name with a fallback to the raw code.
 */
object CountryUi {

    // Bundled country flags. Keys are uppercase ISO 3166-1 alpha-2 codes.
    // Explicit resource references are safer than resources.getIdentifier().
    private val FLAG_RESOURCES: Map<String, Int> = mapOf(
        "DE" to R.drawable.flag_de,
        "NL" to R.drawable.flag_nl,
        "TR" to R.drawable.flag_tr,
        "FI" to R.drawable.flag_fi,
        "FR" to R.drawable.flag_fr,
        "GB" to R.drawable.flag_gb,
        "US" to R.drawable.flag_us,
        "SE" to R.drawable.flag_se,
        "CH" to R.drawable.flag_ch,
        "AT" to R.drawable.flag_at,
        "PL" to R.drawable.flag_pl,
        "IT" to R.drawable.flag_it,
        "ES" to R.drawable.flag_es,
        "UA" to R.drawable.flag_ua,
        "RU" to R.drawable.flag_ru,
        "JP" to R.drawable.flag_jp,
        "SG" to R.drawable.flag_sg,
        "AE" to R.drawable.flag_ae,
        "CA" to R.drawable.flag_ca,
        "AU" to R.drawable.flag_au,
        "IN" to R.drawable.flag_in,
        "KR" to R.drawable.flag_kr,
        "CN" to R.drawable.flag_cn,
        "HK" to R.drawable.flag_hk,
        "TW" to R.drawable.flag_tw,
        "RO" to R.drawable.flag_ro,
        "BG" to R.drawable.flag_bg,
        "CZ" to R.drawable.flag_cz,
        "DK" to R.drawable.flag_dk,
        "NO" to R.drawable.flag_no,
        "BE" to R.drawable.flag_be,
        "IE" to R.drawable.flag_ie,
        "PT" to R.drawable.flag_pt,
        "GR" to R.drawable.flag_gr,
        "HU" to R.drawable.flag_hu,
        "LT" to R.drawable.flag_lt,
        "LV" to R.drawable.flag_lv,
        "EE" to R.drawable.flag_ee,
        "IS" to R.drawable.flag_is,
        "LU" to R.drawable.flag_lu,
        "MT" to R.drawable.flag_mt,
        "CY" to R.drawable.flag_cy,
        "RS" to R.drawable.flag_rs,
        "HR" to R.drawable.flag_hr,
        "SI" to R.drawable.flag_si,
        "SK" to R.drawable.flag_sk,
        "BA" to R.drawable.flag_ba,
        "AL" to R.drawable.flag_al,
        "MK" to R.drawable.flag_mk,
        "MD" to R.drawable.flag_md,
        "AM" to R.drawable.flag_am,
        "GE" to R.drawable.flag_ge,
        "AZ" to R.drawable.flag_az,
        "KZ" to R.drawable.flag_kz,
        "UZ" to R.drawable.flag_uz,
        "IR" to R.drawable.flag_ir,
        "IQ" to R.drawable.flag_iq,
        "QA" to R.drawable.flag_qa,
        "KW" to R.drawable.flag_kw,
        "SA" to R.drawable.flag_sa,
        "OM" to R.drawable.flag_om,
        "BH" to R.drawable.flag_bh,
        "EG" to R.drawable.flag_eg,
        "ZA" to R.drawable.flag_za,
        "BR" to R.drawable.flag_br,
        "AR" to R.drawable.flag_ar,
        "MX" to R.drawable.flag_mx,
        "ID" to R.drawable.flag_id,
        "MY" to R.drawable.flag_my,
        "TH" to R.drawable.flag_th,
        "VN" to R.drawable.flag_vn,
        "PH" to R.drawable.flag_ph,
        "NZ" to R.drawable.flag_nz,
        "IL" to R.drawable.flag_il
    )

    /**
     * Returns the bundled flag drawable for a country, or null when
     * the country code does not have a bundled image.
     */
    fun flagResId(countryCode: String): Int? =
        FLAG_RESOURCES[countryCode.uppercase(Locale.ROOT)]

    fun flagEmoji(countryCode: String): String {
        ServerCategories.findById(countryCode)?.let { return it.icon }
        val cc = countryCode.uppercase(Locale.ROOT)
        if (cc.length != 2 || !cc.all { it in 'A'..'Z' }) return "🌐"
        val sb = StringBuilder()
        for (c in cc) {
            sb.appendCodePoint(0x1F1E6 + (c - 'A'))
        }
        return sb.toString()
    }

    fun nameFa(countryCode: String): String {
        if (countryCode == ServerLibrary.FAVORITES) return "علاقه‌مندی‌ها"
        ServerCategories.findById(countryCode)?.let { return it.titleFa }
        return NAMES[countryCode.uppercase(Locale.ROOT)] ?: countryCode.uppercase(Locale.ROOT)
    }

    fun isCategory(key: String?): Boolean = key == ServerLibrary.FAVORITES || ServerCategories.findById(key) != null

    private val NAMES = mapOf(
        "DE" to "آلمان", "NL" to "هلند", "TR" to "ترکیه", "FI" to "فنلاند",
        "FR" to "فرانسه", "GB" to "بریتانیا", "US" to "آمریکا", "SE" to "سوئد",
        "CH" to "سوئیس", "AT" to "اتریش", "PL" to "لهستان", "IT" to "ایتالیا",
        "ES" to "اسپانیا", "UA" to "اوکراین", "RU" to "روسیه", "JP" to "ژاپن",
        "SG" to "سنگاپور", "AE" to "امارات", "CA" to "کانادا", "AU" to "استرالیا",
        "IN" to "هند", "KR" to "کره جنوبی", "CN" to "چین", "HK" to "هنگ‌کنگ",
        "TW" to "تایوان", "RO" to "رومانی", "BG" to "بلغارستان", "CZ" to "چک",
        "DK" to "دانمارک", "NO" to "نروژ", "BE" to "بلژیک", "IE" to "ایرلند",
        "PT" to "پرتغال", "GR" to "یونان", "HU" to "مجارستان", "LT" to "لیتوانی",
        "LV" to "لتونی", "EE" to "استونی", "IS" to "ایسلند", "LU" to "لوکزامبورگ",
        "MT" to "مالت", "CY" to "قبرس", "RS" to "صربستان", "HR" to "کرواسی",
        "SI" to "اسلوونی", "SK" to "اسلواکی", "BA" to "بوسنی", "AL" to "آلبانی",
        "MK" to "مقدونیه شمالی", "MD" to "مولداوی", "AM" to "ارمنستان",
        "GE" to "گرجستان", "AZ" to "آذربایجان", "KZ" to "قزاقستان",
        "UZ" to "ازبکستان", "IR" to "ایران", "IQ" to "عراق", "QA" to "قطر",
        "KW" to "کویت", "SA" to "عربستان", "OM" to "عمان", "BH" to "بحرین",
        "EG" to "مصر", "ZA" to "آفریقای جنوبی", "BR" to "برزیل", "AR" to "آرژانتین",
        "MX" to "مکزیک", "ID" to "اندونزی", "MY" to "مالزی", "TH" to "تایلند",
        "VN" to "ویتنام", "PH" to "فیلیپین", "NZ" to "نیوزیلند", "IL" to "اسرائیل"
    )
}