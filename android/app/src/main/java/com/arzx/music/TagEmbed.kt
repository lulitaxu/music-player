package com.arzx.music

import android.content.Context
import java.io.File

object TagEmbed {
    fun embed(ctx: Context, file: File, track: Track) {
        try {
            val lyrics = try {
                Lyrics.fetch(ctx, track)
            } catch (_: Throwable) {
                null
            }
            val lyricsText = lyrics?.let { data ->
                val synced = data.synced
                if (!synced.isNullOrEmpty()) {
                    synced.joinToString("\n") { line ->
                        val totalSec = line.timeMs / 1000.0
                        val m = (totalSec / 60).toInt()
                        val s = totalSec - m * 60
                        "[%02d:%05.2f] %s".format(m, s, line.text).trimEnd()
                    }
                } else {
                    data.plainLines.joinToString("\n").trim().ifEmpty { null }
                }
            }
            var art: Pair<ByteArray, String>? = null
            val artUrls = listOfNotNull(track.artworkLarge, track.artworkSmall).distinct()
            for (url in artUrls) {
                val bytes = ArtworkLoader.sourceBytes(ArtworkLoader.sized(url, 1080) ?: url) ?: continue
                val mime = when {
                    bytes.size > 3 &&
                        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
                        bytes[2] == 0xFF.toByte() -> "image/jpeg"
                    bytes.size > 8 &&
                        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                        bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> "image/png"
                    else -> null
                }
                if (mime != null) {
                    art = bytes to mime
                    break
                }
            }
            AudioTags.embed(
                file,
                track.title.takeIf { it.isNotBlank() },
                track.artist.takeIf { it.isNotBlank() },
                lyricsText,
                art?.first,
                art?.second
            )
        } catch (_: Throwable) {
        }
    }
}
