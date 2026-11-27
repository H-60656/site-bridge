package com.nightread.pixiv.ui

import com.nightread.pixiv.core.Container
import com.nightread.pixiv.net.Novel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object NovelQuickActions {

    fun run(novel: Novel, onDone: (String) -> Unit = {}) {
        val settings = Container.settings
        val wantShelf = settings.longPressShelf
        val wantCache = settings.longPressCache
        val wantBookmark = settings.longPressBookmark
        if (!wantShelf && !wantCache && !wantBookmark) {
            onDone("长按动作全部关闭，请到设置里开启")
            return
        }
        Container.appScope.launch {
            val detailed = if (novel.seriesId <= 0L) {
                runCatching { Container.repository.detail(novel.id).novel }.getOrNull()
            } else {
                null
            }
            val base = detailed ?: novel
            val notes = mutableListOf<String>()
            val chapters = if (wantShelf || wantCache) {
                runCatching { Container.repository.chaptersFor(base) }.getOrDefault(listOf(base))
            } else {
                emptyList()
            }
            if (wantShelf || wantCache) {
                Container.meta.save(base)
            }
            if (wantShelf) {
                val added = Container.addToShelf(chapters)
                notes.add(if (added > 1) "已加入书架 $added 章并开始下载" else "已加入书架并开始下载")
            }
            if (wantBookmark) {
                if (settings.loggedIn) {
                    runCatching { Container.repository.bookmarkAdd(novel.id) }
                        .onSuccess {
                            Container.bookmarks.add(base)
                            notes.add("已收藏")
                        }
                        .onFailure { notes.add("收藏失败：${it.message ?: it.javaClass.simpleName}") }
                } else {
                    notes.add("未登录，跳过收藏")
                }
            }
            if (wantCache && !wantShelf) {
                runCatching {
                    Container.download.enqueue(chapters.mapIndexed { index, chapter -> chapter to index })
                }.onSuccess { notes.add(if (chapters.size > 1) "已缓存整个系列 ${chapters.size} 章" else "已缓存 1 章") }
                    .onFailure { notes.add("缓存失败：${it.message ?: it.javaClass.simpleName}") }
            }
            val message = notes.joinToString(" · ")
            withContext(Dispatchers.Main.immediate) { onDone(message) }
        }
    }
}
