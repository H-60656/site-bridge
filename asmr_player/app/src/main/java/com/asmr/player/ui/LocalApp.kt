package com.asmr.player.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.asmr.player.AsmrApp

val LocalApp = staticCompositionLocalOf<AsmrApp> {
    error("AsmrApp is not provided")
}
