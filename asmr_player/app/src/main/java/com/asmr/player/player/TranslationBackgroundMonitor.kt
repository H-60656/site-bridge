package com.asmr.player.player

import com.asmr.player.AsmrApp
import com.asmr.player.data.prefs.translationConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object TranslationBackgroundMonitor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun start(app: AsmrApp) {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                val settings = app.settings.settings.first()
                if (settings.autoTranslateJapanese && settings.translationConfig().ready) {
                    QueueSubtitlePrefetcher.prefetchDownloads(app.library.downloads.first())
                }
                delay(intervalMs())
            }
        }
    }

    private fun intervalMs(): Long = 60_000L
}
