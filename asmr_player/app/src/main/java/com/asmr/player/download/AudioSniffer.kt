package com.asmr.player.download

object AudioSniffer {

    fun extension(header: ByteArray): String? {
        if (header.size < 4) return null
        val text = String(header, 0, minOf(header.size, 12), Charsets.US_ASCII)
        return when {
            text.startsWith("RIFF") && text.length >= 12 && text.substring(8, 12) == "WAVE" -> "wav"
            text.startsWith("fLaC") -> "flac"
            text.startsWith("OggS") -> "ogg"
            text.startsWith("ID3") -> "mp3"
            text.startsWith("FORM") -> "aiff"
            text.startsWith("DSD ") -> "dsf"
            text.startsWith("M4A ") || text.startsWith("mp42") -> "m4a"
            header.size >= 8 && text.substring(4, 8) == "ftyp" -> "m4a"
            header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0 -> "mp3"
            else -> null
        }
    }
}
