package com.asmr.player.util

import java.util.Locale

/**
 * 体积格式化。UI 层与下载通知共用同一实现，避免两处规则漂移。
 */
fun formatSize(bytes: Long): String = when {
    bytes >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
    else -> "$bytes B"
}

/**
 * 倍速标签。顶部胶囊与倍速列表共用，最多两位小数、去掉多余的 0，
 * 但至少保留一位小数："1.0x"、"0.75x"、"1.25x"。
 */
fun formatSpeed(speed: Float): String {
    val trimmed = String.format(Locale.US, "%.2f", speed).trimEnd('0')
    return (if (trimmed.endsWith('.')) trimmed + "0" else trimmed) + "x"
}
