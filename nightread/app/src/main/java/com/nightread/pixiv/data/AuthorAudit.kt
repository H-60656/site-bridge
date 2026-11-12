package com.nightread.pixiv.data

import com.nightread.pixiv.core.Logx
import com.nightread.pixiv.net.Novel

class AuthorAudit(
    private val repository: NovelRepository,
    private val shelf: NovelListStore,
    private val bookmarks: NovelListStore,
    private val history: HistoryStore,
    private val downloads: DownloadStore,
    private val meta: NovelMetaStore,
) {

    data class Report(
        val novelId: Long,
        val detailAuthorId: Long = 0L,
        val detailAuthorName: String = "",
        val listAuthorId: Long = 0L,
        val listAuthorName: String = "",
        val listedInWorks: Boolean? = null,
        val localAuthorName: String = "",
        val applied: Boolean = false,
        val note: String = "",
    )

    suspend fun audit(novelId: Long, listAuthorId: Long, listAuthorName: String): Report {
        val detail = runCatching { repository.detail(novelId).novel }.getOrNull()
        val local = runCatching {
            shelf.all().firstOrNull { it.novelId == novelId }?.author
                ?: history.recent(200).firstOrNull { it.novelId == novelId }?.author
                ?: ""
        }.getOrDefault("")
        if (detail == null) {
            return Report(
                novelId = novelId,
                listAuthorId = listAuthorId,
                listAuthorName = listAuthorName,
                localAuthorName = local,
                note = "详情接口不可用，保持本地记录不变",
            )
        }
        val listed = if (detail.authorId > 0L) {
            val cached = repository.cachedWorks(detail.authorId)
            val cachedHit = cached.any { it.id == novelId }
            when {
                cachedHit -> true
                repository.worksFresh(detail.authorId) && cached.size < 60 -> false
                else -> runCatching {
                    repository.authorWorks(detail.authorId, 200).any { it.id == novelId }
                }.getOrNull()
            }
        } else {
            null
        }
        var applied = false
        if (detail.authorId > 0L) {
            shelf.updateAuthor(novelId, detail.authorId, detail.authorName)
            bookmarks.updateAuthor(novelId, detail.authorId, detail.authorName)
            history.updateAuthor(novelId, detail.authorId, detail.authorName)
            downloads.updateAuthor(novelId, detail.authorId, detail.authorName)
            runCatching { meta.save(detail) }
            applied = true
        }
        val note = when {
            detail.authorId <= 0L -> "详情无作者 ID，保持本地记录"
            listed == true -> "详情作者与作者作品列表一致"
            listed == false -> "作者作品列表未包含本作，仍按详情作者字段"
            else -> "作者作品列表不可用，仅按详情作者字段"
        }
        val report = Report(
            novelId = novelId,
            detailAuthorId = detail.authorId,
            detailAuthorName = detail.authorName,
            listAuthorId = listAuthorId,
            listAuthorName = listAuthorName,
            listedInWorks = listed,
            localAuthorName = local,
            applied = applied,
            note = note,
        )
        if (listAuthorId > 0L && detail.authorId > 0L && listAuthorId != detail.authorId) {
            Logx.w("AuthorCheck", "作者归属不一致 novel=$novelId 列表=$listAuthorId 详情=${detail.authorId}，已按详情修正")
        }
        return report
    }

    fun authorOf(novel: Novel): Pair<Long, String> = novel.authorId to novel.authorName
}
