package com.arzx.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtworkSizedTest {
    @Test
    fun googleusercontentWidthHeight() {
        assertEquals(
            "https://lh3.googleusercontent.com/abc=w1080-h1080-l90-rj",
            ArtworkLoader.sized("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj", 1080)
        )
    }

    @Test
    fun googleusercontentSquare() {
        assertEquals(
            "https://lh3.googleusercontent.com/abc=s544-c",
            ArtworkLoader.sized("https://lh3.googleusercontent.com/abc=s120-c", 544)
        )
    }

    @Test
    fun ytimgUpgrade() {
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            ArtworkLoader.sized("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", 1080)
        )
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg",
            ArtworkLoader.sized("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg", 226)
        )
    }

    @Test
    fun audiusSegments() {
        assertEquals(
            "https://creatornode.audius.co/content/xyz/1000x1000.jpg",
            ArtworkLoader.sized("https://creatornode.audius.co/content/xyz/150x150.jpg", 1080)
        )
    }

    @Test
    fun passthrough() {
        assertNull(ArtworkLoader.sized(null, 1080))
        assertEquals(
            "file:///data/local_art/a.jpg",
            ArtworkLoader.sized("file:///data/local_art/a.jpg", 1080)
        )
    }

    @Test
    fun transliterationParserExactCount() {
        val ok = GeminiParsers.parseTransliteration(
            "{\"lines\":[\"tum hi ho\",\"\",\"ab tum hi ho\"]}", 3
        )
        assertEquals(listOf("tum hi ho", "", "ab tum hi ho"), ok)
        assertNull(GeminiParsers.parseTransliteration("{\"lines\":[\"one\"]}", 3))
        assertNull(GeminiParsers.parseTransliteration("not json", 1))
    }

    @Test
    fun needsTransliterationDetection() {
        assertEquals(true, GeminiParsers.needsTransliteration(listOf("तुम ही हो", "अब तुम ही हो")))
        assertEquals(true, GeminiParsers.needsTransliteration(listOf("أنا بحبك")))
        assertEquals(false, GeminiParsers.needsTransliteration(listOf("tum hi ho", "ab tum hi ho")))
        assertEquals(false, GeminiParsers.needsTransliteration(listOf("", "♪")))
    }
}
