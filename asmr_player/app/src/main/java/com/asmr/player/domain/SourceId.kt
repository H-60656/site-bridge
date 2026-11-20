package com.asmr.player.domain

enum class SourceId(val id: String, val label: String, val hint: String) {
    ASMR_ONE("asmr_one", "ASMR.one", "内置 ECH 直连，沿用原有接口"),
    ASMR_HENTAI("asmr_hentai", "ASMR Hentai", "直连 asmrhentai.net 新站资源"),
    ;

    companion object {
        const val HENTAI_ID_BASE = 1_000_000_000L
        private const val HENTAI_DIGIT_UNIT = 100_000_000_000L

        fun fromId(value: String?): SourceId =
            entries.firstOrNull { it.id == value } ?: ASMR_ONE

        fun isHentai(id: Long): Boolean = id >= HENTAI_ID_BASE

        fun hentaiId(code: String): Long {
            val digits = code.uppercase().removePrefix("RJ").filter(Char::isDigit)
            if (digits.isEmpty()) return 0L
            return HENTAI_ID_BASE + digits.length.toLong() * HENTAI_DIGIT_UNIT + digits.toLong()
        }

        fun hentaiCode(id: Long): String? {
            if (!isHentai(id)) return null
            val offset = id - HENTAI_ID_BASE
            val digits = (offset / HENTAI_DIGIT_UNIT).toInt()
            val value = offset % HENTAI_DIGIT_UNIT
            if (digits <= 0) return null
            return "RJ" + value.toString().padStart(digits, '0')
        }
    }
}
