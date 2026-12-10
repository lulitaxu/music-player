import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import transliterate


def check(lines, expected):
    result = transliterate.transliterate(lines)
    assert result == expected, (lines, result, expected)
    assert len(result) == len(lines)


def test_hindi():
    check(["तुम ही हो", "दिल है कि मानता नहीं"], ["tum hi ho", "dil hai ki maanta nahin"])
    check(["प्यार मोहब्बत ज़िंदगी"], ["pyaar mohabbat zindagi"])
    check(["लड़का लड़की मेरा दिल"], ["ladka ladki mera dil"])
    check(["चाँद संगम नमः"], ["chaand sangam namah"])


def test_bengali():
    check(["আমার সোনার বাংলা আমি তোমায় ভালোবাসি"], ["amar sonar bangla ami tomay bhalobasi"])
    check(["কেমন আছো"], ["kemon achho"])
    check(["বংশ কষ্ট শিক্ষা জ্ঞান"], ["bongsho koshto shikkha gyan"])


def test_arabic_and_urdu():
    check(["أنا بحبك يا حبيبي"], ["ana bahabak ya habibi"])
    check(["قلبي حبيبي"], ["qalabi habibi"])
    check(["الشمس في الليل"], ["alshamas fi allil"])
    check(["محبت نہیں بھائی"], ["mahabat nahin bhai"])


def test_korean():
    check(["봄날의 햇살처럼"], ["bomnalui haetsalcheoreom"])
    check(["사랑 노래 마음 별 꿈 행복"], ["sarang norae maeum byeol kkum haengbok"])
    check(["사랑해요 보고 싶어요"], ["saranghaeyo bogo sipeoyo"])


def test_cyrillic():
    check(["Привет мир"], ["Privet mir"])
    check(["спасибо любовь хорошо"], ["spasibo lyubov khorosho"])
    check(["ПРИВЕТ"], ["PRIVET"])
    check(["дякую Україна"], ["dyakuyu Ukrayina"])


def test_greek():
    check(["Γεια σου κόσμε"], ["Geia sou kosme"])
    check(["αγάπη καρδιά"], ["agapi kardia"])
    check(["μπανάνα αυτό Ευρώπη"], ["banana afto Evropi"])


def test_hebrew():
    check(["שלום אהבה"], ["shalom ahava"])
    check(["שָׁלוֹם"], ["shalom"])


def test_japanese_kana():
    check(["こんにちは"], ["konnichiwa"])
    check(["ありがとう さくら"], ["arigatou sakura"])
    check(["がっこう まっちゃ ラーメン"], ["gakkou matcha raamen"])
    check(["君の名は"], ["君no名wa"])


def test_indic_scripts():
    check(["காதல் அன்பு"], ["kaadal anbu"])
    check(["ప్రేమ నేను"], ["prema nenu"])
    check(["ಪ್ರೇಮ ನಾನು"], ["prema naanu"])
    check(["പ്രേമം സ്നേഹം"], ["premam sneham"])
    check(["ਪਿਆਰ ਦਿਲ ਪੱਕਾ"], ["piaar dil pakka"])
    check(["પ્રેમ દિલ"], ["prem dil"])


def test_thai_armenian_georgian():
    check(["รัก ใจ"], ["rak jai"])
    check(["สวัสดี เพลง"], ["sawasdi phleng"])
    check(["เขา เรา ทำ น้ำ"], ["khao rao tham nam"])
    check(["սեր սիրտ Հայաստան"], ["ser sirt Hayastan"])
    check(["გული მზე"], ["guli mze"])


def test_blank_latin_and_punctuation():
    check(["दिल", "", "hello world 123!", ""], ["dil", "", "hello world 123!", ""])
    check(["दिल, है! १२३"], ["dil, hai! 123"])
    check(["mixed दिल hai"], ["mixed dil hai"])
    check([], [])
    check([""], [""])


def test_unsupported_han():
    assert transliterate.transliterate(["你好世界"]) is None
    assert transliterate.transliterate(["東京大学学生"]) is None
    assert transliterate.transliterate(["心の声"]) is None
    assert transliterate.transliterate(["你好世界 दिल"]) is None


def test_supports():
    assert transliterate.supports(["तुम ही हो"]) is True
    assert transliterate.supports(["আমার সোনার বাংলা"]) is True
    assert transliterate.supports(["أنا بحبك"]) is True
    assert transliterate.supports(["사랑 노래"]) is True
    assert transliterate.supports(["Привет мир"]) is True
    assert transliterate.supports(["Γεια σου"]) is True
    assert transliterate.supports(["君の名は"]) is True
    assert transliterate.supports(["mixed दिल hai"]) is True
    assert transliterate.supports(["hello world"]) is False
    assert transliterate.supports([""]) is False
    assert transliterate.supports([]) is False
    assert transliterate.supports(["你好世界"]) is False
    assert transliterate.supports(["東京大学学生"]) is False


if __name__ == "__main__":
    tests = [(name, fn) for name, fn in sorted(globals().items()) if name.startswith("test_")]
    for name, fn in tests:
        fn()
        print("ok", name)
    print(len(tests), "tests passed")
