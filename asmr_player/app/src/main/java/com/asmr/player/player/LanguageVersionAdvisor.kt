package com.asmr.player.player

import com.asmr.player.data.repo.AsmrRepository
import com.asmr.player.domain.SourceId
import com.asmr.player.util.AppLog

data class LanguageRecommendation(
    val workId: Long,
    val title: String,
    val language: String,
)

object LanguageVersionAdvisor {

    private val LANGUAGES = listOf(
        "简体中文" to listOf("简体中文", "简中", "简体", "中文版", "中文配音", "chinese", "zh-cn", "cn版"),
        "繁體中文" to listOf("繁體中文", "繁体中文", "繁中", "繁体", "zh-tw"),
        "日本語" to listOf("日本語", "日语", "日文版", "日语版", "japanese", "jp版"),
        "English" to listOf("english", "英语", "英文版", "英文配音"),
    )

    private val BRACKETS = Regex("[\\[【（(].*?[\\]】）)]")

    private val cache = mutableMapOf<String, Pair<Long, LanguageRecommendation?>>()
    private const val TTL_MS = 30L * 60 * 1000
    private const val NEGATIVE_TTL_MS = 10L * 60 * 1000
    private val NOISE = Regex("[\\s\\p{Punct}・·〜~ー—－_]+")

    fun languageOf(text: String): Pair<String, Int>? {
        val lower = text.lowercase()
        LANGUAGES.forEachIndexed { rank, (label, tokens) ->
            if (tokens.any { lower.contains(it) }) return label to rank
        }
        return null
    }

    fun baseTitle(title: String): String {
        var base = BRACKETS.replace(title, " ")
        val lowerTokens = LANGUAGES.flatMap { it.second }
        lowerTokens.forEach { token ->
            base = base.replace(Regex(Regex.escape(token), RegexOption.IGNORE_CASE), " ")
        }
        return base.replace(Regex("\\s+"), " ").trim()
    }

    suspend fun recommend(
        repository: AsmrRepository,
        currentWorkId: Long,
        currentTitle: String,
    ): LanguageRecommendation? {
        if (currentTitle.isBlank()) return null
        val base = baseTitle(currentTitle)
        if (base.length < 2) return null
        val key = SourceId.ofId(currentWorkId).id + "|" + normalize(base)
        if (key.length < 2) return null
        val cached = cache[key]
        if (cached != null) {
            val ttl = if (cached.second == null) NEGATIVE_TTL_MS else TTL_MS
            if (System.currentTimeMillis() - cached.first < ttl) return cached.second
        }

        val currentLang = languageOf(currentTitle)?.first ?: languageOf(base)?.first
        val page = repository.search(base, 1, SourceId.ofId(currentWorkId)).getOrNull()
        if (page == null) {
            AppLog.w("LANG", "搜索失败 base=$base")
            return null
        }
        val candidate = page.items
            .asSequence()
            .filter { it.id != currentWorkId }
            .filter { relatedByTitle(key, normalize(baseTitle(it.title))) }
            .mapNotNull { work ->
                val lang = languageOf(work.title)
                    ?: languageOf(work.tags.joinToString(" "))
                    ?: languageOf(work.circleName)
                if (lang == null) null else Triple(work, lang.first, lang.second)
            }
            .filter { it.second != currentLang }
            .minByOrNull { it.third }
            ?.let { LanguageRecommendation(it.first.id, it.first.title, it.second) }

        AppLog.i(
            "LANG",
            "推荐 base=$base 结果=${page.items.size} 命中=${candidate?.title ?: "无"} 当前语言=$currentLang",
        )
        cache[key] = System.currentTimeMillis() to candidate
        return candidate
    }

    fun searchKey(title: String): String {
        val base = baseTitle(title)
        return base.takeIf { it.length >= 2 } ?: title
    }

    private fun normalize(text: String): String =
        NOISE.replace(text.lowercase(), "")

    private fun relatedByTitle(key: String, other: String): Boolean {
        if (key.isEmpty() || other.isEmpty()) return false
        if (other.contains(key)) return true
        if (key.contains(other)) return other.length >= 2
        val shorter = minOf(key.length, other.length)
        if (shorter < 4) return false
        val head = key.take(6)
        return other.contains(head.take(shorter))
    }
}
