package com.arzx.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransliterateTest {

    private fun check(lines: List<String>, expected: List<String>) {
        val result = OfflineTransliterate.transliterate(lines)
        assertEquals(expected, result)
        assertEquals(lines.size, result?.size)
    }

    @Test
    fun hindi() {
        check(listOf("तुम ही हो", "दिल है कि मानता नहीं"), listOf("tum hi ho", "dil hai ki maanta nahin"))
        check(listOf("प्यार मोहब्बत ज़िंदगी"), listOf("pyaar mohabbat zindagi"))
        check(listOf("लड़का लड़की मेरा दिल"), listOf("ladka ladki mera dil"))
        check(listOf("चाँद संगम नमः"), listOf("chaand sangam namah"))
    }

    @Test
    fun bengali() {
        check(listOf("আমার সোনার বাংলা আমি তোমায় ভালোবাসি"), listOf("amar sonar bangla ami tomay bhalobasi"))
        check(listOf("কেমন আছো"), listOf("kemon achho"))
        check(listOf("বংশ কষ্ট শিক্ষা জ্ঞান"), listOf("bongsho koshto shikkha gyan"))
    }

    @Test
    fun arabicAndUrdu() {
        check(listOf("أنا بحبك يا حبيبي"), listOf("ana bahabak ya habibi"))
        check(listOf("قلبي حبيبي"), listOf("qalabi habibi"))
        check(listOf("الشمس في الليل"), listOf("alshamas fi allil"))
        check(listOf("محبت نہیں بھائی"), listOf("mahabat nahin bhai"))
    }

    @Test
    fun korean() {
        check(listOf("봄날의 햇살처럼"), listOf("bomnalui haetsalcheoreom"))
        check(listOf("사랑 노래 마음 별 꿈 행복"), listOf("sarang norae maeum byeol kkum haengbok"))
        check(listOf("사랑해요 보고 싶어요"), listOf("saranghaeyo bogo sipeoyo"))
    }

    @Test
    fun cyrillic() {
        check(listOf("Привет мир"), listOf("Privet mir"))
        check(listOf("спасибо любовь хорошо"), listOf("spasibo lyubov khorosho"))
        check(listOf("ПРИВЕТ"), listOf("PRIVET"))
        check(listOf("дякую Україна"), listOf("dyakuyu Ukrayina"))
    }

    @Test
    fun greek() {
        check(listOf("Γεια σου κόσμε"), listOf("Geia sou kosme"))
        check(listOf("αγάπη καρδιά"), listOf("agapi kardia"))
        check(listOf("μπανάνα αυτό Ευρώπη"), listOf("banana afto Evropi"))
    }

    @Test
    fun hebrew() {
        check(listOf("שלום אהבה"), listOf("shalom ahava"))
        check(listOf("שָׁלוֹם"), listOf("shalom"))
    }

    @Test
    fun japaneseKana() {
        check(listOf("こんにちは"), listOf("konnichiwa"))
        check(listOf("ありがとう さくら"), listOf("arigatou sakura"))
        check(listOf("がっこう まっちゃ ラーメン"), listOf("gakkou matcha raamen"))
        check(listOf("君の名は"), listOf("君no名wa"))
    }

    @Test
    fun indicScripts() {
        check(listOf("காதல் அன்பு"), listOf("kaadal anbu"))
        check(listOf("ప్రేమ నేను"), listOf("prema nenu"))
        check(listOf("ಪ್ರೇಮ ನಾನು"), listOf("prema naanu"))
        check(listOf("പ്രേമം സ്നേഹം"), listOf("premam sneham"))
        check(listOf("ਪਿਆਰ ਦਿਲ ਪੱਕਾ"), listOf("piaar dil pakka"))
        check(listOf("પ્રેમ દિલ"), listOf("prem dil"))
    }

    @Test
    fun thaiArmenianGeorgian() {
        check(listOf("รัก ใจ"), listOf("rak jai"))
        check(listOf("สวัสดี เพลง"), listOf("sawasdi phleng"))
        check(listOf("เขา เรา ทำ น้ำ"), listOf("khao rao tham nam"))
        check(listOf("սեր սիրտ Հայաստան"), listOf("ser sirt Hayastan"))
        check(listOf("გული მზე"), listOf("guli mze"))
    }

    @Test
    fun blankLatinAndPunctuation() {
        check(listOf("दिल", "", "hello world 123!", ""), listOf("dil", "", "hello world 123!", ""))
        check(listOf("दिल, है! १२३"), listOf("dil, hai! 123"))
        check(listOf("mixed दिल hai"), listOf("mixed dil hai"))
        check(emptyList(), emptyList())
        check(listOf(""), listOf(""))
    }

    @Test
    fun unsupportedHan() {
        assertNull(OfflineTransliterate.transliterate(listOf("你好世界")))
        assertNull(OfflineTransliterate.transliterate(listOf("東京大学学生")))
        assertNull(OfflineTransliterate.transliterate(listOf("心の声")))
        assertNull(OfflineTransliterate.transliterate(listOf("你好世界 दिल")))
    }

    @Test
    fun supports() {
        assertTrue(OfflineTransliterate.supports(listOf("तुम ही हो")))
        assertTrue(OfflineTransliterate.supports(listOf("আমার সোনার বাংলা")))
        assertTrue(OfflineTransliterate.supports(listOf("أنا بحبك")))
        assertTrue(OfflineTransliterate.supports(listOf("사랑 노래")))
        assertTrue(OfflineTransliterate.supports(listOf("Привет мир")))
        assertTrue(OfflineTransliterate.supports(listOf("Γεια σου")))
        assertTrue(OfflineTransliterate.supports(listOf("君の名は")))
        assertTrue(OfflineTransliterate.supports(listOf("mixed दिल hai")))
        assertFalse(OfflineTransliterate.supports(listOf("hello world")))
        assertFalse(OfflineTransliterate.supports(listOf("")))
        assertFalse(OfflineTransliterate.supports(emptyList()))
        assertFalse(OfflineTransliterate.supports(listOf("你好世界")))
        assertFalse(OfflineTransliterate.supports(listOf("東京大学学生")))
    }
}
