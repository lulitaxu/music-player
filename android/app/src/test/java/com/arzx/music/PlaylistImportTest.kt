package com.arzx.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistImportTest {
    @Test
    fun parsesLinksAndUris() {
        val id = "37i9dQZF1DXcBWIGoYBM5M"
        assertEquals(id, PlaylistImport.playlistId("https://open.spotify.com/playlist/$id?si=abc"))
        assertEquals(id, PlaylistImport.playlistId("https://open.spotify.com/intl-de/playlist/$id"))
        assertEquals(id, PlaylistImport.playlistId("spotify:playlist:$id"))
        assertEquals(id, PlaylistImport.playlistId(id))
        assertNull(PlaylistImport.playlistId("https://evil.example/playlist/$id"))
        assertNull(PlaylistImport.playlistId("https://open.spotify.com/track/$id"))
        assertNull(PlaylistImport.playlistId("not a link"))
    }
}
