package com.arzx.music

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsFollowTest {
    @Test
    fun followsOnlyWhenOpenAndTrackChanged() {
        assertEquals(true, LyricsFollow.shouldFollow(true, "a", "b"))
        assertEquals(false, LyricsFollow.shouldFollow(true, "a", "a"))
        assertEquals(false, LyricsFollow.shouldFollow(false, "a", "b"))
        assertEquals(false, LyricsFollow.shouldFollow(true, "a", null))
        assertEquals(true, LyricsFollow.shouldFollow(true, null, "b"))
    }

    @Test
    fun staleResultsRejected() {
        assertEquals(true, LyricsFollow.acceptsResult("b", "b"))
        assertEquals(false, LyricsFollow.acceptsResult("a", "b"))
        assertEquals(false, LyricsFollow.acceptsResult(null, "b"))
    }
}
