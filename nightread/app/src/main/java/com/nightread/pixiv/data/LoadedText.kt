package com.nightread.pixiv.data

import com.nightread.pixiv.novel.NovelText

enum class TextSource(val label: String) {
    LOCAL("本地缓存"),
    NETWORK("网络"),
}

data class LoadedText(
    val text: NovelText,
    val local: Boolean,
    val network: Boolean,
) {
    val source: TextSource get() = if (local) TextSource.LOCAL else TextSource.NETWORK
}
