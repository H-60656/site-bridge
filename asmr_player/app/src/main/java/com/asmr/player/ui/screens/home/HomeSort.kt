package com.asmr.player.ui.screens.home

import com.asmr.player.domain.WorkItem
import java.text.Collator
import java.util.Locale

object HomeSort {

    const val DEFAULT = 0
    const val TITLE = 1
    const val DURATION = 2
    const val RATE = 3

    const val SUBTITLE_ALL = 0
    const val SUBTITLE_ONLY = 1
    const val SUBTITLE_NONE = 2

    fun visible(
        items: List<WorkItem>,
        mode: Int,
        hideNsfw: Boolean,
        recommendedIds: Set<Long>,
        subtitleFilter: Int = SUBTITLE_ALL,
        titleOf: (WorkItem) -> String = { it.title },
    ): List<WorkItem> {
        val filtered = items.filter { work ->
            (!hideNsfw || !work.nsfw) && when (subtitleFilter) {
                SUBTITLE_ONLY -> work.hasSubtitle
                SUBTITLE_NONE -> !work.hasSubtitle
                else -> true
            }
        }
        val base = filtered.filterNot { it.id in recommendedIds }
        return when (mode) {
            TITLE -> {
                val collator = Collator.getInstance(Locale.CHINA).apply {
                    strength = Collator.SECONDARY
                }
                base.sortedWith { left, right ->
                    val compared = collator.compare(titleOf(left), titleOf(right))
                    if (compared != 0) compared else left.id.compareTo(right.id)
                }
            }
            DURATION -> base.sortedWith(
                compareByDescending<WorkItem> { it.durationSec > 0 }
                    .thenByDescending { it.durationSec }
                    .thenBy { it.id },
            )
            RATE -> base.sortedWith(
                compareByDescending<WorkItem> { it.rate }
                    .thenByDescending { it.dlCount }
                    .thenBy { it.id },
            )
            else -> base
        }
    }
}
