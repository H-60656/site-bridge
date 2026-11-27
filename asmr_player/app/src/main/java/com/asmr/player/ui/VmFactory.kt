package com.asmr.player.ui

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.asmr.player.AsmrApp
import com.asmr.player.player.PlaybackQueue
import com.asmr.player.ui.screens.detail.DetailViewModel
import com.asmr.player.ui.screens.home.HomeViewModel
import com.asmr.player.ui.screens.library.LibraryViewModel
import com.asmr.player.ui.screens.player.PlayerViewModel
import com.asmr.player.ui.screens.search.SearchViewModel
import com.asmr.player.ui.screens.settings.SettingsViewModel

object VmFactory {

    fun home(app: AsmrApp): ViewModelProvider.Factory = viewModelFactory {
        initializer { HomeViewModel(app.asmr, app.library, app.settings) }
    }

    fun search(app: AsmrApp): ViewModelProvider.Factory = viewModelFactory {
        initializer { SearchViewModel(app.asmr, app.library, app.settings) }
    }

    fun detail(app: AsmrApp, workId: Long): ViewModelProvider.Factory = viewModelFactory {
        initializer {
            DetailViewModel(
                workId = workId,
                repository = app.asmr,
                library = app.library,
                settings = app.settings,
                downloadManager = app.downloads,
                playbackQueue = PlaybackQueue(app.asmr, app.library),
            )
        }
    }

    fun library(app: AsmrApp): ViewModelProvider.Factory = viewModelFactory {
        initializer {
            LibraryViewModel(
                repository = app.asmr,
                library = app.library,
                downloadManager = app.downloads,
                playbackQueue = PlaybackQueue(app.asmr, app.library),
            )
        }
    }

    fun player(app: AsmrApp): ViewModelProvider.Factory = viewModelFactory {
        initializer { PlayerViewModel(app.settings, app.asmr, app.bookmarks) }
    }

    fun settings(app: AsmrApp): ViewModelProvider.Factory = viewModelFactory {
        initializer { SettingsViewModel(app.settings, app.library, app.asmr, app.listeningStats) }
    }
}
