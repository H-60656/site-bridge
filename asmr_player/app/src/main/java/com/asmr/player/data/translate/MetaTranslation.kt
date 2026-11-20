package com.asmr.player.data.translate

import com.asmr.player.domain.WorkDetail

object MetaTranslationKind {
    const val WORK_TITLE = "work_title"
    const val TRACK_TITLE = "track_title"
    const val CIRCLE = "circle"
    const val TAG = "tag"
    const val AUTHOR = "author"
    const val FOLDER = "folder"
}

object MetaTranslationKey {
    private const val SEPARATOR = '\u0001'

    fun of(kind: String, source: String): String = kind + SEPARATOR + source
}

fun Map<String, String>.metaTranslation(kind: String, source: String): String =
    this[MetaTranslationKey.of(kind, source.trim())].orEmpty().ifBlank { source }

fun WorkDetail.withMetaTranslations(translations: Map<String, String>): WorkDetail = copy(
    work = work.copy(
        title = translations.metaTranslation(MetaTranslationKind.WORK_TITLE, work.title),
        circleName = translations.metaTranslation(MetaTranslationKind.CIRCLE, work.circleName),
    ),
)
