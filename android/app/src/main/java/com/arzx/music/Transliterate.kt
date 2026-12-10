package com.arzx.music

object OfflineTransliterate {

    fun supports(lines: List<String>): Boolean {
        val counts = counts(lines)
        var supported = counts[0]
        val unsupported = counts[1]
        val han = counts[2]
        val kana = counts[3]
        var total = supported + unsupported
        if (total == 0) return false
        if (han > kana && han * 5 >= total) return false
        if (kana > 0 && kana >= han) {
            supported += han
            total = supported + unsupported - han
        }
        return supported * 5 >= total * 3
    }

    fun transliterate(lines: List<String>): List<String>? {
        val counts = counts(lines)
        if (counts[0] + counts[1] > 0 && !supports(lines)) return null
        return lines.map { line(it) }
    }

    private val CYR = "а=a б=b в=v г=g д=d е=e ё=yo ж=zh з=z и=i й=y к=k л=l м=m н=n о=o п=p р=r с=s т=t у=u ф=f х=kh ц=ts ч=ch ш=sh щ=shch ъ=a ы=y ь=- э=e ю=yu я=ya і=i ї=yi є=ye ґ=g ђ=dj ћ=ch џ=dzh љ=lj њ=nj ј=j ѓ=gj ќ=kj ѕ=dz ѣ=e ѵ=i"
    private val GREEK = "α=a β=v γ=g δ=d ε=e ζ=z η=i θ=th ι=i κ=k λ=l μ=m ν=n ξ=x ο=o π=p ρ=r σ=s ς=s τ=t υ=y φ=f χ=kh ψ=ps ω=o ά=a έ=e ή=i ί=i ό=o ύ=y ώ=o ϊ=i ΐ=i ϋ=y ΰ=y"
    private val ARM = "ա=a բ=b գ=g դ=d ե=e զ=z է=e ը=y թ=t ժ=zh ի=i լ=l խ=kh ծ=ts կ=k հ=h ձ=dz ղ=gh ճ=ch մ=m յ=y ն=n շ=sh ո=o չ=ch պ=p ջ=j ռ=r ս=s վ=v տ=t ր=r ց=ts ւ=v փ=ph ք=q օ=o ֆ=f և=ev"
    private val GEO = "ა=a ბ=b გ=g დ=d ე=e ვ=v ზ=z თ=t ი=i კ=k ლ=l მ=m ნ=n ო=o პ=p ჟ=zh რ=r ს=s ტ=t უ=u ფ=p ქ=k ღ=gh ყ=q შ=sh ჩ=ch ც=ts ძ=dz წ=ts ჭ=ch ხ=kh ჯ=j ჰ=h"
    private val HEB = "ב=v ג=g ד=d ז=z ח=kh ט=t כ=kh ך=kh ל=l מ=m ם=m נ=n ן=n ס=s פ=f ף=f צ=ts ץ=ts ק=k ר=r ש=sh ת=t"
    private val THAI_CONS = "ก=k ข=kh ค=kh ฆ=kh ง=ng จ=j ฉ=ch ช=ch ซ=s ฌ=ch ญ=y ฎ=d ฏ=t ฐ=th ฑ=th ฒ=th ณ=n ด=d ต=t ถ=th ท=th ธ=th น=n บ=b ป=p ผ=ph ฝ=f พ=ph ฟ=f ภ=ph ม=m ย=y ร=r ล=l ว=w ศ=s ษ=s ส=s ห=h ฬ=l อ=o ฮ=h ฤ=ri ฦ=li"
    private val THAI_VOW = "ะ=a ั=a า=a ิ=i ี=i ึ=ue ื=ue ุ=u ู=u ำ=am ็=-"
    private val THAI_PRE = "เ=e แ=ae โ=o ใ=ai ไ=ai"
    private val ARAB_CONS = "ب=b ت=t ث=th ج=j ح=h خ=kh د=d ذ=dh ر=r ز=z س=s ش=sh ص=s ض=d ط=t ظ=z غ=gh ف=f ق=q ك=k ل=l م=m ن=n ه=h پ=p چ=ch گ=g ژ=zh ڭ=ng ڑ=r ٹ=t ڈ=d ڤ=v ھ=h ہ=h ک=k ں=n"
    private val ARAB_VOW = "ا=a أ=a إ=i آ=a ٱ=a ى=a ة=a ع=a ؤ=u ئ=i ء=- ے=e ې=e ە=a ۀ=a"
    private val KANA = "あ=a い=i う=u え=e お=o か=ka き=ki く=ku け=ke こ=ko さ=sa し=shi す=su せ=se そ=so た=ta ち=chi つ=tsu て=te と=to な=na に=ni ぬ=nu ね=ne の=no は=ha ひ=hi ふ=fu へ=he ほ=ho ま=ma み=mi む=mu め=me も=mo や=ya ゆ=yu よ=yo ら=ra り=ri る=ru れ=re ろ=ro わ=wa を=wo ん=n が=ga ぎ=gi ぐ=gu げ=ge ご=go ざ=za じ=ji ず=zu ぜ=ze ぞ=zo だ=da ぢ=ji づ=zu で=de ど=do ば=ba び=bi ぶ=bu べ=be ぼ=bo ぱ=pa ぴ=pi ぷ=pu ぺ=pe ぽ=po ぁ=a ぃ=i ぅ=u ぇ=e ぉ=o ゎ=wa ゐ=wi ゑ=we ゔ=vu ア=a イ=i ウ=u エ=e オ=o カ=ka キ=ki ク=ku ケ=ke コ=ko サ=sa シ=shi ス=su セ=se ソ=so タ=ta チ=chi ツ=tsu テ=te ト=to ナ=na ニ=ni ヌ=nu ネ=ne ノ=no ハ=ha ヒ=hi フ=fu ヘ=he ホ=ho マ=ma ミ=mi ム=mu メ=me モ=mo ヤ=ya ユ=yu ヨ=yo ラ=ra リ=ri ル=ru レ=re ロ=ro ワ=wa ヲ=wo ン=n ガ=ga ギ=gi グ=gu ゲ=ge ゴ=go ザ=za ジ=ji ズ=zu ゼ=ze ゾ=zo ダ=da ヂ=ji ヅ=zu デ=de ド=do バ=ba ビ=bi ブ=bu ベ=be ボ=bo パ=pa ピ=pi プ=pu ペ=pe ポ=po ァ=a ィ=i ゥ=u ェ=e ォ=o ヮ=wa ヰ=wi ヱ=we ヴ=vu"
    private val KANA_HALF = "ｱ=a ｲ=i ｳ=u ｴ=e ｵ=o ｶ=ka ｷ=ki ｸ=ku ｹ=ke ｺ=ko ｻ=sa ｼ=shi ｽ=su ｾ=se ｿ=so ﾀ=ta ﾁ=chi ﾂ=tsu ﾃ=te ﾄ=to ﾅ=na ﾆ=ni ﾇ=nu ﾈ=ne ﾉ=no ﾊ=ha ﾋ=hi ﾌ=fu ﾍ=he ﾎ=ho ﾏ=ma ﾐ=mi ﾑ=mu ﾒ=me ﾓ=mo ﾔ=ya ﾕ=yu ﾖ=yo ﾗ=ra ﾘ=ri ﾙ=ru ﾚ=re ﾛ=ro ﾜ=wa ｦ=wo ﾝ=n ｧ=a ｨ=i ｩ=u ｪ=e ｫ=o ｬ=ya ｭ=yu ｮ=yo ｯ=-"
    private val JAMO = "ㄱ=g ㄲ=kk ㄴ=n ㄷ=d ㄸ=tt ㄹ=r ㅁ=m ㅂ=b ㅃ=pp ㅅ=s ㅆ=ss ㅇ=ng ㅈ=j ㅉ=jj ㅊ=ch ㅋ=k ㅌ=t ㅍ=p ㅎ=h ㅏ=a ㅐ=ae ㅑ=ya ㅒ=yae ㅓ=eo ㅔ=e ㅕ=yeo ㅖ=ye ㅗ=o ㅛ=yo ㅜ=u ㅠ=yu ㅡ=eu ㅢ=ui ㅣ=i"
    private val INDIC = """dev|900|97f|a|1|1|1|n|्|़|क=k ख=kh ग=g घ=gh ङ=ng च=ch छ=chh ज=j झ=jh ञ=ny ट=t ठ=th ड=d ढ=dh ण=n त=t थ=th द=d ध=dh न=n ऩ=n प=p फ=ph ब=b भ=bh म=m य=y र=r ऱ=r ल=l ळ=l ऴ=l व=v श=sh ष=sh स=s ह=h क़=q ख़=kh ग़=gh ज़=z ड़=d ढ़=dh फ़=f य़=y|अ=a आ=aa इ=i ई=i उ=u ऊ=u ऋ=ri ऌ=li ए=e ऐ=ai ऑ=o ओ=o औ=au ॐ=om|ा=aa ि=i ी=i ु=u ू=u ृ=ri ॄ=ri ॅ=e ॆ=e े=e ै=ai ॉ=o ॊ=o ो=o ौ=au|क=q ख=kh ग=gh ज=z ड=d ढ=dh फ=f य=y|ं=anus ँ=candra ः=visarga|०=0 १=1 २=2 ३=3 ४=4 ५=5 ६=6 ७=7 ८=8 ९=9|-|-|ज्ञ=gy
ben|980|9ff|o|1|0|0|ng|্|়|ক=k খ=kh গ=g ঘ=gh ঙ=ng চ=ch ছ=chh জ=j ঝ=jh ঞ=n ট=t ঠ=th ড=d ঢ=dh ণ=n ত=t থ=th দ=d ধ=dh ন=n প=p ফ=f ব=b ভ=bh ম=m য=j র=r ল=l শ=sh ষ=sh স=s হ=h ৎ=t ড়=r ঢ়=rh য়=y|অ=o আ=a ই=i ঈ=i উ=u ঊ=u ঋ=ri এ=e ঐ=oi ও=o ঔ=ou|া=a ি=i ী=i ু=u ূ=u ৃ=ri ে=e ৈ=oi ো=o ৌ=ou|ড=r ঢ=rh য=y|ং=anus ঁ=candra ঃ=visarga|০=0 ১=1 ২=2 ৩=3 ৪=4 ৫=5 ৬=6 ৭=7 ৮=8 ৯=9|-|-|জ্ঞ=gy ক্ষ=kh/kkh
gur|a00|a7f|a|1|1|0|n|੍|਼|ਕ=k ਖ=kh ਗ=g ਘ=gh ਙ=ng ਚ=ch ਛ=chh ਜ=j ਝ=jh ਞ=ny ਟ=t ਠ=th ਡ=d ਢ=dh ਣ=n ਤ=t ਥ=th ਦ=d ਧ=dh ਨ=n ਪ=p ਫ=ph ਬ=b ਭ=bh ਮ=m ਯ=y ਰ=r ਲ=l ਵ=v ਸ=s ਹ=h ਲ਼=l ਸ਼=sh ਖ਼=kh ਗ਼=gh ਜ਼=z ਫ਼=f|ਅ=a ਆ=aa ਇ=i ਈ=ee ਉ=u ਊ=oo ਏ=e ਐ=ai ਓ=o ਔ=au|ਾ=aa ਿ=i ੀ=ee ੁ=u ੂ=oo ੇ=e ੈ=ai ੋ=o ੌ=au|ਖ=kh ਗ=gh ਜ=z ਫ=f ਲ=l ਸ=sh|ਂ=anus ਁ=candra ੱ=addak|੦=0 ੧=1 ੨=2 ੩=3 ੪=4 ੫=5 ੬=6 ੭=7 ੮=8 ੯=9 ੴ=ikonkar|-|-|-
guj|a80|aff|a|1|1|0|m|્|-|ક=k ખ=kh ગ=g ઘ=gh ઙ=ng ચ=ch છ=chh જ=j ઝ=jh ઞ=ny ટ=t ઠ=th ડ=d ઢ=dh ણ=n ત=t થ=th દ=d ધ=dh ન=n પ=p ફ=ph બ=b ભ=bh મ=m ય=y ર=r લ=l વ=v શ=sh ષ=sh સ=s હ=h ળ=l|અ=a આ=aa ઇ=i ઈ=i ઉ=u ઊ=u ઋ=ru એ=e ઐ=ai ઓ=o ઔ=au|ા=aa િ=i ી=i ુ=u ૂ=u ૃ=ru ે=e ૈ=ai ો=o ૌ=au|-|ં=anus ઁ=candra ઃ=visarga|૦=0 ૧=1 ૨=2 ૩=3 ૪=4 ૫=5 ૬=6 ૭=7 ૮=8 ૯=9|-|-|જ્ઞ=gy
tam|b80|bff|a|0|0|0|m|்|-|க=k ங=ng ச=ch ஞ=ny ட=t ண=n த=th ந=n ப=p ம=m ய=y ர=r ல=l வ=v ழ=zh ள=l ற=r ன=n ஜ=j ஷ=sh ஸ=s ஹ=h|அ=a ஆ=aa இ=i ஈ=ee உ=u ஊ=oo எ=e ஏ=e ஐ=ai ஒ=o ஓ=o ஔ=au|ா=aa ி=i ீ=ee ு=u ூ=oo ெ=e ே=e ை=ai ொ=o ோ=o ௌ=au|-|ஂ=anus ஃ=visarga|௦=0 ௧=1 ௨=2 ௩=3 ௪=4 ௫=5 ௬=6 ௭=7 ௮=8 ௯=9|க=g ச=s ட=d த=d ப=b|ங ஞ ண ந ம ன|-
tel|c00|c7f|a|0|0|0|m|్|-|క=k ఖ=kh గ=g ఘ=gh ఙ=ng చ=ch ఛ=chh జ=j ఝ=jh ఞ=ny ట=t ఠ=th డ=d ఢ=dh ణ=n త=t థ=th ద=d ధ=dh న=n ప=p ఫ=ph బ=b భ=bh మ=m య=y ర=r ఱ=r ల=l ళ=l వ=v శ=sh ష=sh స=s హ=h|అ=a ఆ=aa ఇ=i ఈ=ee ఉ=u ఊ=oo ఋ=ru ఎ=e ఏ=e ఐ=ai ఒ=o ఓ=o ఔ=au|ా=aa ి=i ీ=ee ు=u ూ=oo ృ=ru ె=e ే=e ై=ai ొ=o ో=o ౌ=au|-|ం=anus ః=visarga|౦=0 ౧=1 ౨=2 ౩=3 ౪=4 ౫=5 ౬=6 ౭=7 ౮=8 ౯=9|-|-|-
kan|c80|cff|a|0|0|0|m|್|-|ಕ=k ಖ=kh ಗ=g ಘ=gh ಙ=ng ಚ=ch ಛ=chh ಜ=j ಝ=jh ಞ=ny ಟ=t ಠ=th ಡ=d ಢ=dh ಣ=n ತ=t ಥ=th ದ=d ಧ=dh ನ=n ಪ=p ಫ=ph ಬ=b ಭ=bh ಮ=m ಯ=y ರ=r ಱ=r ಲ=l ಳ=l ವ=v ಶ=sh ಷ=sh ಸ=s ಹ=h|ಅ=a ಆ=aa ಇ=i ಈ=ee ಉ=u ಊ=oo ಋ=ru ಎ=e ಏ=e ಐ=ai ಒ=o ಓ=o ಔ=au|ಾ=aa ಿ=i ೀ=ee ು=u ೂ=oo ೃ=ru ೆ=e ೇ=e ೈ=ai ೊ=o ೋ=o ೌ=au|-|ಂ=anus ಃ=visarga|೦=0 ೧=1 ೨=2 ೩=3 ೪=4 ೫=5 ೬=6 ೭=7 ೮=8 ೯=9|-|-|-
mal|d00|d7f|a|0|0|0|m|്|-|ക=k ഖ=kh ഗ=g ഘ=gh ങ=ng ച=ch ഛ=chh ജ=j ഝ=jh ഞ=ny ട=t ഠ=th ഡ=d ഢ=dh ണ=n ത=t ഥ=th ദ=d ധ=dh ന=n പ=p ഫ=ph ബ=b ഭ=bh മ=m യ=y ര=r ല=l വ=v ശ=sh ഷ=sh സ=s ഹ=h ള=l ഴ=zh റ=r ൻ=n ൽ=l ൾ=l ൿ=k ർ=r ൺ=n|അ=a ആ=aa ഇ=i ഈ=ee ഉ=u ഊ=oo ഋ=ri എ=e ഏ=e ഐ=ai ഒ=o ഓ=o ഔ=au|ാ=aa ി=i ീ=ee ു=u ൂ=oo ൃ=ri െ=e േ=e ൈ=ai ൊ=o ോ=o ൗ=au ൌ=au|-|ം=anus ഃ=visarga|൦=0 ൧=1 ൨=2 ൩=3 ൪=4 ൫=5 ൬=6 ൭=7 ൮=8 ൯=9|-|-|-"""
    private val BOUNDARY = " \t\n([{«\"'‘“/-–—:;,.!?…|"

    private fun table(s: String): Map<Char, String> {
        val out = HashMap<Char, String>()
        if (s == "-") return out
        for (entry in s.split(" ")) {
            val eq = entry.indexOf('=')
            val value = entry.substring(eq + 1)
            out[entry[0]] = if (value == "-") "" else value
        }
        return out
    }

    private fun words(s: String): List<String> = s.split(" ").map { if (it == "-") "" else it }

    private class Indic(
        val lo: Int,
        val hi: Int,
        val inherent: String,
        val finalDrop: Boolean,
        val aaFinal: Boolean,
        val medialDrop: Boolean,
        val anus: String,
        val virama: Char,
        val nukta: String,
        val cons: Map<Char, String>,
        val vow: Map<Char, String>,
        val matra: Map<Char, String>,
        val nuktaMap: Map<Char, String>,
        val signs: Map<Char, String>,
        val extra: Map<Char, String>,
        val voiced: Map<Char, String>,
        val nasals: Set<Char>,
        val clusters: List<Pair<String, String>>
    )

    private fun parseIndic(): List<Indic> {
        val scripts = mutableListOf<Indic>()
        for (row in INDIC.split("\n")) {
            val f = row.split("|")
            val clusters = mutableListOf<Pair<String, String>>()
            if (f[18] != "-") {
                for (entry in f[18].split(" ")) {
                    val eq = entry.indexOf('=')
                    clusters.add(Pair(entry.substring(0, eq), entry.substring(eq + 1)))
                }
            }
            scripts.add(
                Indic(
                    f[1].toInt(16), f[2].toInt(16), f[3], f[4] == "1", f[5] == "1", f[6] == "1",
                    f[7], f[8][0], f[9], table(f[10]), table(f[11]), table(f[12]), table(f[13]),
                    table(f[14]), table(f[15]), table(f[16]),
                    if (f[17] == "-") emptySet() else f[17].split(" ").map { it[0] }.toSet(),
                    clusters
                )
            )
        }
        return scripts
    }

    private val indicScripts = parseIndic()
    private val simple: Map<Char, String> = table(CYR) + table(ARM) + table(GEO)
    private val greekMap = table(GREEK)
    private val hebMap = table(HEB)
    private val thaiConsMap = table(THAI_CONS)
    private val thaiVowMap = table(THAI_VOW)
    private val thaiPreMap = table(THAI_PRE)
    private val arabConsMap = table(ARAB_CONS)
    private val arabVowMap = table(ARAB_VOW)
    private val kanaMap = table(KANA)
    private val kanaHalfMap = table(KANA_HALF)
    private val jamoMap = table(JAMO)
    private val hangulInit = words("g kk n d tt r m b pp s ss - j jj ch k t p h")
    private val hangulMed = words("a ae ya yae eo e yeo ye o wa wae oe yo u wo we wi yu eu ui i")
    private val hangulFin = words("- k k k n n n t l l l l l l l l m p p t t ng t t k t p t")
    private val arabDiac = mapOf(
        'ً' to "an", 'ٌ' to "un", 'ٍ' to "in", 'َ' to "a", 'ُ' to "u", 'ِ' to "i",
        'ٰ' to "a", 'ّ' to "", 'ْ' to "", 'ٓ' to "", 'ٔ' to "", 'ٕ' to ""
    )
    private val arabSpecial = mapOf(
        "الله" to "allah", "ٱلله" to "allah", "والله" to "wallah", "لله" to "lillah", "بالله" to "billah"
    )
    private val hebDiac = mapOf(
        'ְ' to "e", 'ֱ' to "e", 'ֲ' to "a", 'ֳ' to "o", 'ִ' to "i", 'ֵ' to "e", 'ֶ' to "e",
        'ַ' to "a", 'ָ' to "a", 'ֹ' to "o", 'ֻ' to "u", 'ּ' to "", 'ׁ' to "", 'ׂ' to "", 'ֽ' to "", 'ֿ' to ""
    )
    private val greekBase = mapOf(
        'ά' to 'α', 'έ' to 'ε', 'ή' to 'η', 'ί' to 'ι', 'ό' to 'ο', 'ύ' to 'υ', 'ώ' to 'ω', 'ϊ' to 'ι', 'ϋ' to 'υ'
    )

    private fun classify(cp: Int): Int {
        if (cp in 0x41..0x5A || cp in 0x61..0x7A || (cp in 0xC0..0x24F && cp != 0xD7 && cp != 0xF7)) return 5
        if (cp in 0x1E00..0x1EFF || cp in 0xFF21..0xFF3A || cp in 0xFF41..0xFF5A) return 5
        if (cp in 0x3040..0x309F || cp in 0x30A0..0x30FF || cp in 0x31F0..0x31FF || cp in 0xFF66..0xFF9D) return 4
        if (cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF || cp in 0x20000..0x2FA1F) return 3
        if (cp in 0x370..0x3FF || cp in 0x400..0x52F || cp in 0x530..0x58F
            || cp in 0x590..0x5FF || cp in 0x600..0x6FF || cp in 0x750..0x77F
            || cp in 0x8A0..0x8FF || cp in 0x900..0x97F || cp in 0x980..0x9FF
            || cp in 0xA00..0xA7F || cp in 0xA80..0xAFF || cp in 0xB80..0xBFF
            || cp in 0xC00..0xC7F || cp in 0xC80..0xCFF || cp in 0xD00..0xD7F
            || cp in 0xE00..0xE7F || cp in 0x10A0..0x10FF || cp in 0x1100..0x11FF
            || cp in 0x1C90..0x1CBF || cp in 0x1F00..0x1FFF || cp in 0x2D00..0x2D2F
            || cp in 0x3130..0x318F || cp in 0xA960..0xA97F || cp in 0xAC00..0xD7FF
            || cp in 0xFB1D..0xFB4F || cp in 0xFB50..0xFDFF || cp in 0xFE70..0xFEFF
        ) return 1
        if (cp in 0x700..0x74F || cp in 0x780..0x7BF || cp in 0x800..0x89F
            || cp in 0xB00..0xB7F || cp in 0xD80..0xDFF || cp in 0xE80..0xFFF
            || cp in 0x1000..0x109F || cp in 0x1200..0x18FF || cp in 0x1900..0x1DFF
            || cp in 0x2C00..0x2CFF || cp in 0x2D30..0x2DFF || cp in 0x3100..0x312F
            || cp in 0x31A0..0x31EF || cp in 0xA000..0xAFFF
        ) return 2
        return 0
    }

    private fun counts(lines: List<String>): IntArray {
        var supported = 0
        var unsupported = 0
        var han = 0
        var kana = 0
        for (line in lines) {
            var idx = 0
            while (idx < line.length) {
                val cp = Character.codePointAt(line, idx)
                idx += Character.charCount(cp)
                when (classify(cp)) {
                    1 -> supported++
                    4 -> {
                        supported++
                        kana++
                    }
                    3 -> {
                        unsupported++
                        han++
                    }
                    2 -> unsupported++
                }
            }
        }
        return intArrayOf(supported, unsupported, han, kana)
    }

    private fun isUpper(cp: Int): Boolean {
        return cp in 0x41..0x5A || (cp in 0xC0..0xDE && cp != 0xD7)
            || cp in 0x386..0x38F || cp in 0x391..0x3AB || cp in 0x400..0x42F
            || (cp in 0x460..0x52F && cp % 2 == 0) || cp in 0x531..0x556
            || cp in 0x10A0..0x10C5 || cp in 0x1C90..0x1CBA || cp in 0x1F08..0x1F0F
            || cp in 0x1F18..0x1F1D || cp in 0x1F28..0x1F2F || cp in 0x1F38..0x1F3F
            || cp in 0x1F48..0x1F4D || cp in 0x1F59..0x1F5F || cp in 0x1F68..0x1F6F
            || cp in 0x1F88..0x1F8F || cp in 0x1F98..0x1F9F || cp in 0x1FA8..0x1FAF
            || cp in 0x1FB8..0x1FBC || cp in 0x1FC8..0x1FCC || cp in 0x1FD8..0x1FDB
            || cp in 0x1FE8..0x1FEC || cp in 0x1FF8..0x1FFC
    }

    private fun isLower(cp: Int): Boolean {
        return cp in 0x61..0x7A || (cp in 0xDF..0xFF && cp != 0xF7)
            || cp in 0x3AC..0x3CE || cp in 0x430..0x44F || cp in 0x450..0x45F
            || (cp in 0x461..0x52F && cp % 2 == 1) || cp in 0x561..0x586
            || cp in 0x10D0..0x10FA
    }

    private fun lowerChar(ch: Char): Char {
        val cp = ch.code
        val tonos = when (cp) {
            0x386 -> 0x3AC
            0x388 -> 0x3AD
            0x389 -> 0x3AE
            0x38A -> 0x3AF
            0x38C -> 0x3CC
            0x38E -> 0x3CD
            0x38F -> 0x3CE
            else -> -1
        }
        if (tonos >= 0) return tonos.toChar()
        if (cp in 0x391..0x3A1 || cp in 0x3A3..0x3AB) return (cp + 0x20).toChar()
        if (cp in 0x400..0x40F) return (cp + 0x50).toChar()
        if (cp in 0x410..0x42F) return (cp + 0x20).toChar()
        if (cp in 0x460..0x52F && cp % 2 == 0) return (cp + 1).toChar()
        if (cp in 0x531..0x556) return (cp + 0x30).toChar()
        if (cp in 0x10A0..0x10C5) return (cp + 0x30).toChar()
        if (cp in 0x1C90..0x1CBA) return (cp - 0xBC0).toChar()
        return ch
    }

    private fun applyCase(value: String, line: String, i: Int, consumed: Int): String {
        if (value.isEmpty() || !isUpper(line[i].code)) return value
        var nxt: Int? = null
        var j = i + consumed
        while (j < line.length) {
            if (classify(line[j].code) != 0) {
                nxt = line[j].code
                break
            }
            j++
        }
        var prv: Int? = null
        j = i - 1
        while (j >= 0) {
            if (classify(line[j].code) != 0) {
                prv = line[j].code
                break
            }
            j--
        }
        val nextUpper = nxt != null && isUpper(nxt)
        val prevUpper = prv != null && isUpper(prv) && !(nxt != null && isLower(nxt))
        if (nextUpper || prevUpper) return value.uppercase()
        return value[0].uppercaseChar() + value.substring(1)
    }

    private fun wordStart(line: String, i: Int): Boolean = i == 0 || line[i - 1] in BOUNDARY

    private fun indicFor(cp: Int): Indic? {
        for (sc in indicScripts) {
            if (cp in sc.lo..sc.hi) return sc
        }
        return null
    }

    private fun finalSyllable(line: String, pos: Int, sc: Indic): Boolean {
        var j = pos
        while (j < line.length && line[j].code in sc.lo..sc.hi && line[j] !in sc.cons && line[j] !in sc.vow) {
            j++
        }
        return j >= line.length || line[j].code !in sc.lo..sc.hi
    }

    private fun anusvara(line: String, i: Int, sc: Indic): String {
        if (i + 1 < line.length && line[i + 1] in sc.cons) {
            val base = sc.cons[line[i + 1]]
            if (base in listOf("t", "th", "d", "dh", "n", "ch", "chh", "j", "jh", "ny")) return "n"
            if (base in listOf("p", "ph", "b", "bh", "m", "f")) return if (sc.lo == 0x980) "ng" else "m"
            if (base in listOf("k", "kh", "q")) return if (sc.lo == 0x980) "ng" else "n"
            if (base in listOf("g", "gh", "ng")) return "n"
            if (sc.lo == 0xA80) return "n"
        }
        return sc.anus
    }

    private fun isArabic(ch: Char): Boolean {
        val cp = ch.code
        if (ch in "،؛؟۔٪٭") return false
        if (cp in 0x660..0x669 || cp in 0x6F0..0x6F9) return false
        return cp in 0x600..0x6FF || cp in 0x750..0x77F || cp in 0x8A0..0x8FF
            || cp in 0xFB50..0xFDFF || cp in 0xFE70..0xFEFF
    }

    private fun arabicWord(word: String): String {
        val chars = mutableListOf<Char>()
        val diacs = mutableListOf<String>()
        for (ch in word) {
            if (ch == 'ـ') continue
            if (ch in arabDiac && chars.isNotEmpty()) {
                diacs[diacs.size - 1] = diacs[diacs.size - 1] + ch
            } else {
                chars.add(ch)
                diacs.add("")
            }
        }
        val plain = chars.joinToString("")
        arabSpecial[plain]?.let { return it }
        var start = 0
        var prefix = ""
        if (chars.size >= 3 && chars[0] in "اٱ" && chars[1] == 'ل' && chars[2] !in "اى") {
            prefix = "al"
            start = 2
        }
        val out = StringBuilder(prefix)
        var prevCat = if (prefix.isNotEmpty()) "article" else "start"
        var prevBlock = false
        var prevCh = ' '
        for (idx in start until chars.size) {
            val ch = chars[idx]
            val diac = diacs[idx]
            val shadda = 'ّ' in diac
            val sukun = 'ْ' in diac
            val vowelDiac = diac.map { arabDiac[it] ?: "" }.joinToString("")
            var base: String
            var cat: String
            when {
                ch in arabVowMap -> {
                    base = arabVowMap[ch] ?: ""
                    cat = "vowel"
                    if (ch == 'ئ' && idx + 1 < chars.size && chars[idx + 1] in "يی") base = ""
                }
                ch == 'و' -> {
                    if (shadda || prevCat in listOf("start", "vowel", "article", "consx")) {
                        base = "w"
                        cat = "consx"
                    } else {
                        base = "u"
                        cat = "vowel"
                    }
                }
                ch in "يی" -> {
                    when {
                        prevCh == 'ئ' && !shadda -> {
                            base = "i"
                            cat = "vowel"
                        }
                        shadda || prevCat in listOf("start", "vowel", "article", "consx") -> {
                            base = "y"
                            cat = "consx"
                        }
                        else -> {
                            base = "i"
                            cat = "vowel"
                        }
                    }
                }
                ch in arabConsMap -> {
                    base = arabConsMap[ch] ?: ""
                    cat = "cons"
                }
                else -> {
                    base = ""
                    cat = "other"
                }
            }
            if (prevCat == "cons" && cat == "cons" && !prevBlock && ch != 'ھ') out.append("a")
            if (shadda && (cat == "cons" || cat == "consx") && base.isNotEmpty()) base += base
            out.append(base).append(vowelDiac)
            prevBlock = sukun || vowelDiac.isNotEmpty()
            prevCat = if (vowelDiac.isNotEmpty()) "vowel" else cat
            prevCh = ch
        }
        return out.toString()
    }

    private fun isHebrew(ch: Char): Boolean = ch.code in 0x590..0x5FF && ch !in "־׃׀"

    private fun hebrewWord(word: String): String {
        val chars = mutableListOf<Char>()
        val diacs = mutableListOf<String>()
        for (ch in word) {
            if (ch in hebDiac && chars.isNotEmpty()) {
                diacs[diacs.size - 1] = diacs[diacs.size - 1] + ch
            } else {
                chars.add(ch)
                diacs.add("")
            }
        }
        var hasVowel = false
        for (diac in diacs) {
            for (d in diac) {
                if ((hebDiac[d] ?: "").isNotEmpty()) hasVowel = true
            }
        }
        val out = StringBuilder()
        var prevCat = "start"
        var prevCh = ' '
        for (idx in chars.indices) {
            val ch = chars[idx]
            val diac = diacs[idx]
            val vowelDiac = diac.map { if (it == 'ְ' && idx != 0) "" else hebDiac[it] ?: "" }.joinToString("")
            var base: String
            var cat: String
            when {
                ch in "אע" -> {
                    base = when {
                        hasVowel || vowelDiac.isNotEmpty() -> ""
                        idx + 1 < chars.size && chars[idx + 1] == 'ו' -> ""
                        else -> "a"
                    }
                    cat = "vowel"
                }
                ch == 'ה' -> {
                    if (idx == chars.size - 1 && idx > 0 && vowelDiac.isEmpty()) {
                        base = "a"
                        cat = "vowel"
                    } else {
                        base = "h"
                        cat = "cons"
                    }
                }
                ch == 'ו' -> {
                    when {
                        vowelDiac == "o" || vowelDiac == "u" -> {
                            base = ""
                            cat = "vowel"
                        }
                        prevCh in "אע" -> {
                            base = "o"
                            cat = "vowel"
                        }
                        idx == 0 || prevCat == "vowel" -> {
                            base = "v"
                            cat = "consx"
                        }
                        else -> {
                            base = "o"
                            cat = "vowel"
                        }
                    }
                }
                ch == 'י' -> {
                    if (idx == 0 || prevCat == "vowel") {
                        base = "y"
                        cat = "consx"
                    } else {
                        base = "i"
                        cat = "vowel"
                    }
                }
                ch in hebMap -> {
                    base = hebMap[ch] ?: ""
                    cat = "cons"
                    if ('ּ' in diac) {
                        base = when (ch) {
                            'ב' -> "b"
                            'כ' -> "k"
                            'פ' -> "p"
                            else -> base
                        }
                    }
                    if (ch == 'ש' && 'ׂ' in diac) base = "s"
                }
                else -> {
                    base = ""
                    cat = "other"
                }
            }
            if (!hasVowel && prevCat == "cons" && cat == "cons") out.append("a")
            out.append(base).append(vowelDiac)
            prevCat = if (vowelDiac.isNotEmpty()) "vowel" else cat
            prevCh = ch
        }
        return out.toString()
    }

    private fun line(line: String): String {
        val out = StringBuilder()
        var i = 0
        val n = line.length
        var indic: Indic? = null
        var syll = 0
        var prev = "start"
        var double = false
        var kanaVowel = ""
        while (i < n) {
            val ch = line[i]
            val cp = ch.code
            val sc = indicFor(cp)
            if (sc != null && ch !in "।॥") {
                if (indic !== sc) {
                    indic = sc
                    syll = 0
                    prev = "start"
                    double = false
                }
                var base: String? = null
                var consumed = 0
                for ((key, value) in sc.clusters) {
                    if (line.startsWith(key, i)) {
                        val parts = value.split("/")
                        base = if (syll == 0) parts[0] else parts[parts.size - 1]
                        consumed = key.length
                        break
                    }
                }
                if (base == null && ch in sc.cons) {
                    base = sc.cons[ch]
                    consumed = 1
                    if (sc.nukta != "-" && i + 1 < n && line[i + 1].toString() == sc.nukta && ch in sc.nuktaMap) {
                        base = sc.nuktaMap[ch]
                        consumed = 2
                    }
                }
                if (base != null) {
                    var b: String = base
                    if (ch in sc.voiced && syll > 0 && prev in listOf("vowel", "sign", "nasalvirama")
                        && !(i + consumed < n && line[i + consumed] == sc.virama)
                    ) {
                        b = sc.voiced[ch] ?: b
                    }
                    if (double) {
                        b = b[0].toString() + b
                        double = false
                    }
                    val j = i + consumed
                    if (j < n && line[j] == sc.virama) {
                        out.append(b)
                        prev = if (ch in sc.nasals) "nasalvirama" else "virama"
                        i = j + 1
                        continue
                    }
                    if (j < n && line[j] in sc.matra) {
                        var vowel = sc.matra[line[j]] ?: ""
                        if (vowel == "aa" && sc.aaFinal && finalSyllable(line, j + 1, sc)) vowel = "a"
                        out.append(b).append(vowel)
                        syll++
                        prev = "vowel"
                        i = j + 1
                        continue
                    }
                    var drop = false
                    if (sc.finalDrop && syll > 0 && finalSyllable(line, j, sc)
                        && !(j < n && sc.signs[line[j]] == "visarga")
                        && !(sc.lo == 0x980 && prev in listOf("virama", "sign"))
                    ) {
                        drop = true
                    } else if (sc.medialDrop && syll > 0 && prev == "vowel" && j < n
                        && line[j] in sc.cons && j + 1 < n && line[j + 1] in sc.matra
                    ) {
                        drop = true
                    }
                    out.append(if (drop) b else b + sc.inherent)
                    syll++
                    prev = "vowel"
                    i = j
                    continue
                }
                if (ch in sc.vow) {
                    var vowel = sc.vow[ch] ?: ""
                    if (vowel == "aa" && sc.aaFinal && syll > 0 && finalSyllable(line, i + 1, sc)) vowel = "a"
                    out.append(vowel)
                    syll++
                    prev = "vowel"
                    i++
                    continue
                }
                if (ch in sc.matra) {
                    out.append(sc.matra[ch])
                    syll++
                    prev = "vowel"
                    i++
                    continue
                }
                if (ch in sc.signs) {
                    when (sc.signs[ch]) {
                        "addak" -> double = true
                        "anus" -> out.append(anusvara(line, i, sc))
                        "candra" -> out.append("n")
                        "visarga" -> out.append(if (finalSyllable(line, i + 1, sc)) "h" else "")
                    }
                    prev = "sign"
                    i++
                    continue
                }
                if (ch in sc.extra) {
                    out.append(sc.extra[ch])
                    i++
                    continue
                }
                i++
                continue
            }
            indic = null
            syll = 0
            prev = "start"
            double = false
            if (ch in "\u200c\u200d\ufeff") {
                i++
                continue
            }
            if (cp in 0x660..0x669) {
                out.append((cp - 0x660).toString())
                i++
                continue
            }
            if (cp in 0x6F0..0x6F9) {
                out.append((cp - 0x6F0).toString())
                i++
                continue
            }
            if (cp in 0xFF01..0xFF5E) {
                out.append((cp - 0xFEE0).toChar())
                i++
                continue
            }
            if (isArabic(ch)) {
                var j = i
                while (j < n && isArabic(line[j])) j++
                out.append(arabicWord(line.substring(i, j)))
                i = j
                continue
            }
            if (isHebrew(ch)) {
                var j = i
                while (j < n && isHebrew(line[j])) j++
                out.append(hebrewWord(line.substring(i, j)))
                i = j
                continue
            }
            if (cp in 0xAC00..0xD7A3) {
                val s = cp - 0xAC00
                out.append(hangulInit[s / 588]).append(hangulMed[s % 588 / 28]).append(hangulFin[s % 28])
                i++
                continue
            }
            if (cp in 0x1100..0x1112) {
                out.append(hangulInit[cp - 0x1100])
                i++
                continue
            }
            if (cp in 0x1161..0x1175) {
                out.append(hangulMed[cp - 0x1161])
                i++
                continue
            }
            if (cp in 0x11A8..0x11C2) {
                out.append(hangulFin[cp - 0x11A8 + 1])
                i++
                continue
            }
            if (ch in jamoMap) {
                out.append(jamoMap[ch])
                i++
                continue
            }
            if (ch in kanaMap || ch in kanaHalfMap || ch in "っッｯゃゅょャュョｬｭｮー") {
                if (ch == 'ー') {
                    out.append(kanaVowel)
                    i++
                    continue
                }
                if (ch in "っッｯ") {
                    var nxt = ""
                    if (i + 1 < n) nxt = kanaMap[line[i + 1]] ?: kanaHalfMap[line[i + 1]] ?: ""
                    if (nxt.startsWith("ch")) {
                        out.append("t")
                    } else if (nxt.isNotEmpty() && nxt[0] !in "aiueon") {
                        out.append(nxt[0])
                    }
                    i++
                    continue
                }
                val small = mapOf(
                    'ゃ' to "a", 'ゅ' to "u", 'ょ' to "o", 'ャ' to "a", 'ュ' to "u", 'ョ' to "o",
                    'ｬ' to "a", 'ｭ' to "u", 'ｮ' to "o"
                )
                if (ch in small) {
                    val value = "y" + small[ch]
                    out.append(value)
                    kanaVowel = value.substring(value.length - 1)
                    i++
                    continue
                }
                var value = kanaMap[ch] ?: kanaHalfMap[ch] ?: ""
                if (ch in "はへ" && (i + 1 >= n || line[i + 1] in BOUNDARY)) {
                    var before = 0
                    var j = i - 1
                    while (j >= 0 && classify(line[j].code) in listOf(3, 4)) {
                        before++
                        j--
                    }
                    if (before >= 2) value = if (ch == 'は') "wa" else "e"
                }
                if (i + 1 < n && line[i + 1] in small) {
                    val stem = if (value.endsWith("i")) value.dropLast(1) else value
                    value = if (stem.endsWith("sh") || stem.endsWith("ch") || stem.endsWith("j")) {
                        stem + small[line[i + 1]]
                    } else {
                        stem + "y" + small[line[i + 1]]
                    }
                    i++
                }
                out.append(value)
                if (value.isNotEmpty() && value[value.length - 1] in "aiueo") {
                    kanaVowel = value.substring(value.length - 1)
                }
                i++
                continue
            }
            if (cp in 0x0E00..0x0E7F) {
                if (ch in thaiPreMap && i + 1 < n && line[i + 1] in thaiConsMap) {
                    val consCh = line[i + 1]
                    val cons = thaiConsMap[consCh] ?: ""
                    if (ch == 'เ' && i + 2 < n && line[i + 2] == 'า') {
                        out.append(if (consCh == 'อ') "ao" else cons + "ao")
                        i += 3
                        continue
                    }
                    if (i + 2 < n && line[i + 2] in "รลว"
                        && (i + 3 >= n || line[i + 3] in thaiConsMap || line[i + 3] in "่้๊๋")
                    ) {
                        out.append(cons).append(thaiConsMap[line[i + 2]]).append(thaiPreMap[ch])
                        i += 3
                        continue
                    }
                    out.append(cons).append(thaiPreMap[ch])
                    i += 2
                    continue
                }
                if (ch in thaiConsMap) {
                    if (i + 1 < n && line[i + 1] == '์') {
                        i += 2
                        continue
                    }
                    if (ch == 'อ' && wordStart(line, i) && i + 1 < n && line[i + 1] == 'ย') {
                        i++
                        continue
                    }
                    if (ch == 'ห' && wordStart(line, i) && i + 2 < n && line[i + 1] in "งญนมยรลว" && line[i + 2] in thaiVowMap) {
                        i++
                        continue
                    }
                    if (ch == 'ท' && wordStart(line, i) && i + 1 < n && line[i + 1] == 'ร') {
                        out.append("s")
                        i += 2
                        continue
                    }
                    if (ch == 'ร' && i + 1 < n && line[i + 1] == 'ร') {
                        out.append("a")
                        i += 2
                        continue
                    }
                    val value = thaiConsMap[ch] ?: ""
                    if (i + 1 < n && line[i + 1] in thaiVowMap) {
                        out.append(value).append(thaiVowMap[line[i + 1]])
                        i += 2
                        continue
                    }
                    if (wordStart(line, i) && i + 2 < n && line[i + 1] in thaiConsMap && line[i + 2] in thaiVowMap) {
                        out.append(value).append("a")
                        i++
                        continue
                    }
                    out.append(value)
                    i++
                    continue
                }
                if (ch in thaiVowMap) {
                    out.append(thaiVowMap[ch])
                    i++
                    continue
                }
                if (cp in 0x0E50..0x0E59) {
                    out.append((cp - 0x0E50).toString())
                    i++
                    continue
                }
                i++
                continue
            }
            val low = lowerChar(ch)
            if (low in greekMap) {
                if (i + 1 < n) {
                    val low2 = lowerChar(line[i + 1])
                    val pair = "" + (greekBase[low] ?: low) + (greekBase[low2] ?: low2)
                    if (pair in listOf("ου", "αυ", "ευ", "γγ", "μπ", "ντ", "γκ")) {
                        val value = when (pair) {
                            "ου" -> "ou"
                            "αυ", "ευ" -> {
                                var nxt = if (i + 2 < n) lowerChar(line[i + 2]) else ' '
                                nxt = greekBase[nxt] ?: nxt
                                if (nxt in "θκξπστφχψ") {
                                    if (pair == "αυ") "af" else "ef"
                                } else {
                                    if (pair == "αυ") "av" else "ev"
                                }
                            }
                            "γγ" -> "ng"
                            "μπ" -> if (wordStart(line, i)) "b" else "mp"
                            "ντ" -> if (wordStart(line, i)) "d" else "nt"
                            else -> if (wordStart(line, i)) "g" else "ng"
                        }
                        out.append(applyCase(value, line, i, 2))
                        i += 2
                        continue
                    }
                }
                out.append(applyCase(greekMap[low] ?: "", line, i, 1))
                i++
                continue
            }
            if (low in simple) {
                if (low == 'ո' && i + 1 < n && lowerChar(line[i + 1]) == 'ւ') {
                    out.append(applyCase("u", line, i, 2))
                    i += 2
                    continue
                }
                out.append(applyCase(simple[low] ?: "", line, i, 1))
                i++
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }
}
