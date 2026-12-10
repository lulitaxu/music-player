package com.arzx.music

object LyricsFollow {
    fun shouldFollow(overlayVisible: Boolean, shownKey: String?, currentKey: String?): Boolean =
        overlayVisible && currentKey != null && shownKey != currentKey

    fun acceptsResult(requestedKey: String?, currentKey: String?): Boolean =
        requestedKey != null && requestedKey == currentKey
}
