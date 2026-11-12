package com.asmr.player.download

object TrackNames {

    private val mediaExt = setOf("wav", "mp3", "flac", "m4a", "ogg", "opus", "aac", "vtt", "lrc", "txt", "srt", "ass", "ssa")

    fun stripExtensions(raw: String): String {
        var name = raw.substringAfterLast('/').trim()
        while (name.substringAfterLast('.', "").lowercase() in mediaExt) {
            name = name.substringBeforeLast('.')
        }
        return name
    }

    fun normalize(raw: String): String {
        var name = stripExtensions(raw).lowercase()
        val prefix = name.substringBefore('_')
        if (prefix.length == 12 && prefix.all { it.isDigit() || it in 'a'..'f' }) {
            name = name.substringAfter('_', name)
        }
        return name
    }
}
