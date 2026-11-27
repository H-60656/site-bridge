package com.asmr.player.domain

private val RJ_CODE = Regex("(?i)^RJ\\d{1,10}$")

fun rjCodeQuery(query: String): String? {
    val clean = query.trim()
    if (clean.isEmpty() || clean.length > 18 || !RJ_CODE.matches(clean)) return null
    return clean.uppercase()
}

fun workIdQuery(query: String): Long? {
    val clean = query.trim()
    if (clean.isEmpty() || clean.length > 18) return null
    if (clean.all { it in '0'..'9' }) {
        return clean.toLongOrNull()?.takeIf { it > 0 }
    }
    val code = rjCodeQuery(clean) ?: return null
    return SourceId.hentaiId(code).takeIf { it > 0 }
}

fun searchWorkId(query: String, source: SourceId, page: Int): Long? {
    if (page > 1) return null
    return when (source) {
        SourceId.ASMR_HENTAI -> rjCodeQuery(query)?.let(SourceId::hentaiId)
        SourceId.ASMR_MOON -> null
        SourceId.ASMR_ONE -> if (rjCodeQuery(query) == null) workIdQuery(query) else null
    }
}
