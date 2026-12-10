package com.arzx.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiParsersTest {

    @Test
    fun vibeValid() {
        val parsed = GeminiParsers.parseVibePlaylist(
            """{"name":"Rainy Dhaka","tracks":[{"title":"A","artist":"X"},{"title":"B","artist":"Y"}]}"""
        )
        assertEquals("Rainy Dhaka", parsed?.name)
        assertEquals(listOf(SongPick("A", "X"), SongPick("B", "Y")), parsed?.tracks)
    }

    @Test
    fun vibeFencedAndProseWrapped() {
        val parsed = GeminiParsers.parseVibePlaylist(
            "Here you go:\n```json\n{\"name\":\"N\",\"tracks\":[{\"title\":\"A\",\"artist\":\"X\"}]}\n```"
        )
        assertEquals(1, parsed?.tracks?.size)
    }

    @Test
    fun vibeDropsMalformedAndDuplicates() {
        val parsed = GeminiParsers.parseVibePlaylist(
            """{"name":"N","tracks":[{"title":"A","artist":"X"},{"title":"","artist":"Y"},{"artist":"Z"},"junk",{"title":"a","artist":"x"},{"title":"B","artist":"Y"}]}"""
        )
        assertEquals(listOf(SongPick("A", "X"), SongPick("B", "Y")), parsed?.tracks)
    }

    @Test
    fun vibeCapsCountAndLengths() {
        val tracks = (1..30).joinToString(",") {
            """{"title":"Song $it ${"t".repeat(300)}","artist":"Artist $it ${"a".repeat(300)}"}"""
        }
        val parsed = GeminiParsers.parseVibePlaylist(
            """{"name":"${"n".repeat(200)}","tracks":[$tracks]}"""
        )
        assertEquals(12, parsed?.tracks?.size)
        assertEquals(60, parsed?.name?.length)
        assertTrue(parsed!!.tracks.all { it.title.length <= 120 && it.artist.length <= 120 })
    }

    @Test
    fun vibeRejectsEmptyAndGarbage() {
        assertNull(GeminiParsers.parseVibePlaylist("""{"name":"N","tracks":[]}"""))
        assertNull(GeminiParsers.parseVibePlaylist("""{"name":"N"}"""))
        assertNull(GeminiParsers.parseVibePlaylist("not json at all"))
        assertNull(GeminiParsers.parseVibePlaylist(""))
    }

    @Test
    fun vibeRejectsOversizedRaw() {
        val huge = """{"name":"N","tracks":[{"title":"${"t".repeat(100_000)}","artist":"X"}]}"""
        assertNull(GeminiParsers.parseVibePlaylist(huge))
    }

    @Test
    fun insightValid() {
        val parsed = GeminiParsers.parseLyricsInsight(
            """{"meaning":"It is about leaving home.","mood":"wistful","themes":["home","distance","home",""]}"""
        )
        assertEquals("It is about leaving home.", parsed?.meaning)
        assertEquals("wistful", parsed?.mood)
        assertEquals(listOf("home", "distance"), parsed?.themes)
    }

    @Test
    fun insightPartialStillParses() {
        val parsed = GeminiParsers.parseLyricsInsight("""{"meaning":"Only this."}""")
        assertEquals("Only this.", parsed?.meaning)
        assertEquals("", parsed?.mood)
        assertEquals(emptyList<String>(), parsed?.themes)
    }

    @Test
    fun insightCapsAndRejectsMissingMeaning() {
        val parsed = GeminiParsers.parseLyricsInsight(
            """{"meaning":"${"m".repeat(2000)}","mood":"${"x".repeat(100)}","themes":[${(1..9).joinToString(",") { "\"theme$it\"" }}]}"""
        )
        assertEquals(600, parsed?.meaning?.length)
        assertEquals(40, parsed?.mood?.length)
        assertEquals(5, parsed?.themes?.size)
        assertNull(GeminiParsers.parseLyricsInsight("""{"mood":"sad","themes":["loss"]}"""))
        assertNull(GeminiParsers.parseLyricsInsight("""{"meaning":"  "}"""))
        assertNull(GeminiParsers.parseLyricsInsight("{broken"))
    }

    @Test
    fun smartValidCapsAtSix() {
        val items = (1..10).joinToString(",") {
            """{"title":"Song $it","artist":"Artist $it","reason":"fits the mood"}"""
        }
        val parsed = GeminiParsers.parseSmartNext("""{"suggestions":[$items]}""")
        assertEquals(6, parsed?.size)
        assertEquals("fits the mood", parsed?.first()?.reason)
    }

    @Test
    fun smartDropsMalformedKeepsReasonOptional() {
        val parsed = GeminiParsers.parseSmartNext(
            """{"suggestions":[{"title":"A","artist":"X"},{"title":"","artist":"Y"},42,{"title":"B","artist":"Y","reason":"${"r".repeat(300)}"}]}"""
        )
        assertEquals(2, parsed?.size)
        assertEquals("", parsed?.get(0)?.reason)
        assertEquals(120, parsed?.get(1)?.reason?.length)
    }

    @Test
    fun smartRejectsEmptyAndGarbage() {
        assertNull(GeminiParsers.parseSmartNext("""{"suggestions":[]}"""))
        assertNull(GeminiParsers.parseSmartNext("""{"suggestions":[{"title":"","artist":""}]}"""))
        assertNull(GeminiParsers.parseSmartNext("[]"))
    }

    @Test
    fun envelopeExtractsText() {
        val envelope =
            """{"candidates":[{"content":{"role":"model","parts":[{"text":"{\"a\":1}"}]}}]}"""
        assertEquals("""{"a":1}""", GeminiParsers.extractText(envelope))
    }

    @Test
    fun envelopeJoinsPartsAndRejectsMissing() {
        val envelope =
            """{"candidates":[{"content":{"parts":[{"text":"one "},{"text":"two"}]}}]}"""
        assertEquals("one two", GeminiParsers.extractText(envelope))
        assertNull(GeminiParsers.extractText("""{"candidates":[]}"""))
        assertNull(GeminiParsers.extractText("""{"error":{"code":400}}"""))
        assertNull(GeminiParsers.extractText("garbage"))
    }
}
