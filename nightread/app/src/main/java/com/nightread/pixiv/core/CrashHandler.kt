package com.nightread.pixiv.core

import android.content.Context
import java.lang.Thread.UncaughtExceptionHandler

class CrashHandler(
    private val context: Context,
    private val previous: UncaughtExceptionHandler?,
) : UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, error: Throwable) {
        runCatching {
            Logx.e("Crash", "uncaught in ${thread.name}", error)
        }
        previous?.uncaughtException(thread, error)
    }

    companion object {
        fun install(context: Context) {
            val current = Thread.getDefaultUncaughtExceptionHandler()
            if (current is CrashHandler) return
            Thread.setDefaultUncaughtExceptionHandler(CrashHandler(context, current))
        }
    }
}
