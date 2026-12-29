package com.voiceread.cast

import com.voiceread.book.ChapterIndexEntry
import com.voiceread.book.SentenceSplitter
import com.voiceread.book.TxtChapterIndexer
import com.voiceread.book.CoreText
import java.io.File
import java.nio.charset.Charset

/**
 * 选项 A（保底默认 · 0 模型 / 0 额外内存）：纯本地中文/双语小说角色与对话归属引擎。
 *
 * 经 521 万字《九阳通天.txt》实测调优的核心机制：
 *  1. 2 字人名前缀熵归并（彻底消除“林渊淡/林渊点/林渊眼”等粘连伪词）；
 *  2. 明确定义句一票定音性别打分（“他叫林渊 / 她名为顾淑琴 / 师妹名为赵采莲”）+ 紧邻性别词 + 用字先验；
 *  3. 自动抽取剧情一句话身份简介与代表台词；
 *  4. 逐章精确拆解旁白与对话：同行前置主语 → 同行单字代词(他/她)同性别回指 → 下行后置归属 → 章内称谓映射 → 双人交替轮询。
 */
object FastCastScanner {
    const val ID_NARRATOR = "narrator"
    const val ID_OTHER_MALE = "other_male"
    const val ID_OTHER_FEMALE = "other_female"
    const val MAX_TOP_NAMED = 30

    private val SURNAMES: Set<Char> = (
        "赵钱孙李周吴郑王冯陈褚卫蒋沈韩杨朱秦尤许何吕施张孔曹严华金魏陶姜戚谢邹喻柏水窦章云苏潘葛奚范彭郎" +
        "鲁韦昌马苗凤花方俞任袁柳酆鲍史唐费廉岑薛雷贺倪汤滕殷罗毕郝邬安常乐于时傅皮卞齐康伍余元卜顾孟平黄" +
        "和穆萧尹姚邵湛汪祁毛禹狄米贝明臧计伏成戴谈宋茅庞熊纪舒屈项祝董梁杜阮蓝闵席季麻强贾路娄危江童颜郭" +
        "梅盛林刁钟徐邱骆高夏蔡田樊胡凌霍虞万支柯昝管卢莫经房裘缪干解应宗丁宣贲邓郁单杭洪包诸左石崔吉钮龚" +
        "程嵇邢滑裴陆荣翁荀羊於惠甄曲家封芮羿储靳汲邴糜松井段富巫乌焦巴弓牧隗山谷车侯宓蓬全郗班仰秋仲伊宫" +
        "宁仇栾暴甘钭厉戎祖武符刘景詹束龙叶幸司韶郜黎蓟薄印宿白怀蒲邰从鄂索咸籍赖卓蔺屠蒙池乔阴鬱胥能苍双" +
        "闻莘党翟谭贡劳逄姬申扶堵冉宰郦雍卻璩桑桂濮牛寿通边扈燕冀郏浦尚农温别庄晏柴瞿阎充慕连茹习宦艾鱼容" +
        "向古易慎戈廖庾终暨居衡步都耿满弘匡国文寇广禄阙东欧殳沃利蔚越夔隆师巩厍聂晁勾敖融冷訾辛阚那简饶空" +
        "曾毋沙乜养鞠须丰巢关蒯相查后荆红游竺权逯盖益桓傲叶洛墨楚君南宫北冥西门独孤上官欧阳慕容轩辕令狐司徒"
    ).toSet()

    private val STOP_CHARS: Set<Char> = (
        "这那他她它我不你的是了在有也都很就还又却便只才把被向对给从说道问笑冷轻低大微缓突忽连急叹惊怒喝喊叫" +
        "看听闻转回走站坐来去上下左右前后里外大小多少高低长短新旧好坏真假美丑善恶强弱生死天地玄黄宇宙洪荒风" +
        "云雷电水火木金土东西南北中一二三四五六七八九十百千万亿两几每各诸众全半"
    ).toSet()

    private val BAD_THIRD_CHARS: Set<Char> = (
        "淡点眼心颔微轻沉抬转皱嘴神目眉闻听见看摇摆伸握缓忽突随冷笑叹思意脸双手步话声语双眸唇袖脚拳掌剑身" +
        "一不已也便竟却则又再正刚已未并将要欲肯能会敢想说问笑"
    ).toSet()

    private val FEMALE_NAME_CHARS: Set<Char> = (
        "霜琴姝燕霞珠绫婵瞳莲兰雪月瑶嫣婉柔汐琳萱凝馨莹魅妃凤蝶韵灵诗梦曦妍莉娜婷雅萍梅竹菊荷桃樱杏芸茜茹" +
        "菲薇蕊蔓菁蓉彤娇妮媚娴淑贞慧雯倩婉儿"
    ).toSet()

    private val MALE_NAME_CHARS: Set<Char> = (
        "渊衷仁龙虎霸雄豪威刚猛铁军峰涛雷烈苍冥弑狂炎尊坤乾震昊宇轩铭浩博伟强斌毅鹏飞豹狼啸罡煞剑刀武战修德忠义诚"
    ).toSet()

    private val FEMALE_STRICT_CUES = listOf(
        "美妇", "师娘", "圣女", "仙子", "公主", "少女", "女子", "姑娘", "小姐", "夫人",
        "师姐", "师妹", "女帝", "女弟子", "女修", "神女", "妖女", "魔女", "侍女", "师姑",
        "娇躯", "俏脸", "红唇", "美眸", "玉手", "玉容", "娇声",
        "柔声", "妩媚", "绝色", "美人", "妻子", "娘亲", "婆婆", "女儿", "道侣", "表妹"
    )
    private val MALE_STRICT_CUES = listOf(
        "青年", "少年", "男子", "老者", "大长老", "家主", "师尊", "师父", "师兄", "师弟",
        "公子", "少爷", "老祖", "宗主", "皇帝", "剑眉", "虎躯", "大汉", "汉子", "夫君",
        "老夫", "本座", "老头", "大爷", "男弟子", "男人", "男修"
    )

    private val FEMALE_ALIAS_MAP = listOf("美妇", "师娘", "圣女", "仙子", "公主", "少女", "姑娘", "夫人", "师姐", "师妹", "女子")
    private val MALE_ALIAS_MAP = listOf("老者", "大长老", "青年", "少年", "家主", "师兄", "师弟", "公子", "少爷", "老祖", "宗主", "长老", "男子")

    private val PALETTE = longArrayOf(
        0xFF4F46E5, 0xFFDB2777, 0xFF0284C7, 0xFF059669, 0xFFD97706,
        0xFF7C3AED, 0xFFE11D48, 0xFF0D9488, 0xFFEA580C, 0xFF2563EB,
        0xFF9333EA, 0xFF16A34A, 0xFFCA8A04, 0xFFDC2626, 0xFF0891B2
    )

    private const val VERBS =
        "(?:道|说道|說道|說著|說完|問道|問起|答曰|曰|開口|开口|说完|说着|嘀咕|低语|打趣|感叹|吩咐|嘱咐|催促|提醒|质疑|提议|" +
        "问道|笑道|冷笑道|怒道|喝道|轻语道|低声道|沉声道|淡淡道|开口道|回应道|回答道|叫道|喊道|传音道|安慰道|提醒道|解释道|柔声道|" +
        "朗声道|惊呼道|叹道|冷声道|微笑道|念道|应道|挑明道|苦笑道|抚须道|大喜道|轻叹道|答道|回答|回应|问|说|答|喊|叫|反问|追问|" +
        "解释|表示|补充|補充|說|問)"

    private val INTRO_REGEX = Regex("""(?:名为|名叫|叫做|叫|乃是|正是|便是)([\u4E00-\u9FFF]{2,3})(?=[，。！？、\s]|的|之)""")
    private val GENDER_DEFINITIVE_FEMALE = Regex("""(?:她(?:名为|名叫|叫做|叫|乃是|正是|便是)|(?:师妹|师姐|美妇|少女|圣女|仙子|公主|姑娘|夫人|女子|女弟子|女修|神女)(?:[，,]?\s*)(?:名为|名叫|叫做|叫))([\u4E00-\u9FFF]{2,3})""")
    private val GENDER_DEFINITIVE_MALE = Regex("""(?:他(?:名为|名叫|叫做|叫|乃是|正是|便是)|(?:师兄|师弟|青年|少年|老者|大长老|家主|公子|少爷|男子)(?:名为|名叫|叫做|叫))([\u4E00-\u9FFF]{2,3})""")
    // Match a complete speech verb before trying the looser action + verb pattern.
    // Otherwise two-character names absorb the first character of "说道" or "笑道".
    private const val COMPOUND =
        "(?:东方|東方|欧阳|歐陽|南宫|南宮|慕容|司马|司馬|上官|诸葛|諸葛|司徒|独孤|獨孤|令狐|西门|西門|轩辕|軒轅|皇甫|长孙|" +
        "長孫)"
    private const val PERSON = """(?:$COMPOUND[\u4E00-\u9FFF]{1,2}?|[\u4E00-\u9FFF]{2,3}?)"""
    private const val SPEAKER = """($PERSON)(?:(?:对|對|向|跟)[\u4E00-\u9FFF]{1,6})?"""
    private val compoundSurname = Regex(COMPOUND)
    // Separate action words from short names before trying loose speech tags.
    private const val ACTION =
        "(?:立刻|马上|突然|忽然|平静|嘴角|眉头|眼神|眼睛|目光|反问|平淡|淡淡|微微|轻轻|轻声|微笑|笑着|笑了|冷冷|忍不住|连忙|" +
        "面对|一边|转身|沉声|缓缓|赶紧|摇头|摇了|点头|点了|看向|看着|望着|盯着|听着|瞪着|抬头|抬起|停顿|反应|脸色|面色|神色|" +
        "开口|开玩笑|打来电话|压着|看了|侧过|忽地|想了想|摸了|皱眉|挑眉|交代|吩咐|再次|颔首|连声|大声|低声|问了|补了|[向对跟給给問问說说把被])"
    // A colon may follow just the speaker or a short action instead of a speech verb.
    private val ACTION_PRE = Regex("""(?<![\u4E00-\u9FFF])($PERSON)(?:$ACTION[^。！？“”「」"\n]{0,20}[，,：:]|[：:])\s*[“「"]""")
    private val ACTION_POST = Regex("""[”」"]\s*($PERSON)$ACTION[^。！？“”「」"\n]{0,15}$VERBS[。！？，,；.]""")
    private val actionStart = Regex("""^(?:$ACTION|$VERBS|[：:])""")
    private val objectMarker = Regex("""(?:看[着向]|望[着向]|盯[着住]|听[到见过]|面[对向]|交代|吩咐|嘱咐|提醒|告诉|安慰|质问|询问|问|骂|[对對跟给把被向])""")
    private val clauseBreak = Regex("[，,；;。！？]")
    private val narrativeLead = Regex("""(?:名为|名為|叫作|叫做|所谓|所謂|称为|称作|写着|写下|印着|输入了?|搜[索尋]了?|那句|这句|这行|发了个)$""")
    private val narrativeTail = Regex("""^(?:[一二三四五六七八九十两几]?个?字|一词|这个词|这句话|这一句|的(?:字样|意思|称号|名字|架子|微信|消息)|地一声|的一声|直响)""")

    private val DIRECT_PRE = Regex("""(?<![\u4E00-\u9FFF])$SPEAKER$VERBS[：:，,]\s*[“「"]""")
    private val DIRECT_POST = Regex("""[”」"]\s*$SPEAKER$VERBS[。！？，,；.]""")
    private val DLG_PRE_REGEX = Regex("""([\u4E00-\u9FFF]{2,3})[^。！？“”「」"\n]{0,14}$VERBS[：:]\s*[“「"]""")
    private val DLG_POST_REGEX = Regex("""[”」"]\s*[\r\n]+\s*([\u4E00-\u9FFF]{2,3})[^。！？“”「」"\n]{0,18}$VERBS[。！\n]""")
    private val SPEECH_TAG = Regex("""$VERBS[：:，,。！？；.]?\s*$""")
    private val SENTENCE_END = Regex("""[。！？；]""")
    private val QUOTE_REGEX = Regex("""[“「"]([^”」"\n]+)[”」"]""")

    /**
     * 扫描本地 TXT 书籍全书主要人物（最多返回 旁白 + 前 30 实名角色 + 其他男/女兜底）。
     * 按章流式读取。长书会按章节抽样建立候选名单。
     */
    fun scanTxtBook(
        file: File,
        chapters: List<ChapterIndexEntry>,
        charset: Charset
    ): CastScanReport {
        val t0 = System.currentTimeMillis()
        return scanChapters(chapters.size) { idx ->
            TxtChapterIndexer.readChapterParagraphs(file, chapters[idx], charset).joinToString("\n")
        }.let { it.copy(elapsedMs = System.currentTimeMillis() - t0) }
    }

    /** 取前几章样本判断全书是否为拉丁字母文本 / Samples the opening chapters to see whether the book is Latin-script. */
    private fun isLatinBook(chapterCount: Int, chapterTextProvider: (Int) -> String): Boolean {
        val sample = StringBuilder()
        var taken = 0
        for (ci in 0 until minOf(chapterCount, 8)) {
            val text = chapterTextProvider(ci)
            if (text.isBlank()) continue
            sample.append(text.take(4000)).append(' ')
            if (++taken >= 3) break
        }
        return SentenceSplitter.isMostlyLatin(sample.toString())
    }

    fun scanChapters(
        chapterCount: Int,
        chapterTextProvider: (Int) -> String
    ): CastScanReport {
        // 英文等拉丁字母书籍交由 EnglishCastScanner 处理 / Latin-script books go to EnglishCastScanner.
        if (isLatinBook(chapterCount, chapterTextProvider)) {
            return EnglishCastScanner.scanChapters(chapterCount, chapterTextProvider)
        }
        val t0 = System.currentTimeMillis()
        val rawCounts = HashMap<String, Int>(512)
        val chapSpread = HashMap<String, MutableSet<Int>>(512)
        val introSnippets = HashMap<String, String>(256)
        val sampleLines = HashMap<String, String>(256)
        val definitiveFemale = HashMap<String, Int>(128)
        val definitiveMale = HashMap<String, Int>(128)
        val nearFemale = HashMap<String, Int>(256)
        val nearMale = HashMap<String, Int>(256)

        // 长书保留前 150 章，再从其余章节中均匀抽样 250 章。
        val indicesToScan: List<Int> = if (chapterCount <= 420) {
            (0 until chapterCount).toList()
        } else {
            val head = (0 until 150).toList()
            val step = ((chapterCount - 150) / 250.0).coerceAtLeast(1.0)
            val tail = (0 until 250).map { (150 + it * step).toInt().coerceAtMost(chapterCount - 1) }
            (head + tail).distinct()
        }

        for (ci in indicesToScan) {
            val ch = chapterTextProvider(ci)
            if (ch.isEmpty()) continue

            for (m in GENDER_DEFINITIVE_FEMALE.findAll(ch)) {
                val n = m.groupValues[1]
                if (isCandidateName(n)) {
                    definitiveFemale[n] = (definitiveFemale[n] ?: 0) + 1
                }
            }
            for (m in GENDER_DEFINITIVE_MALE.findAll(ch)) {
                val n = m.groupValues[1]
                if (isCandidateName(n)) {
                    definitiveMale[n] = (definitiveMale[n] ?: 0) + 1
                }
            }
            for (m in INTRO_REGEX.findAll(ch)) {
                val n = m.groupValues[1]
                if (isCandidateName(n)) {
                    rawCounts[n] = (rawCounts[n] ?: 0) + 2
                    chapSpread.getOrPut(n) { HashSet() }.add(ci)
                    if (n !in introSnippets) {
                        val s = (m.range.first - 12).coerceAtLeast(0)
                        val e = (m.range.last + 26).coerceAtMost(ch.length)
                        introSnippets[n] = cleanSummarySnippet(ch.substring(s, e))
                    }
                }
            }
            // Speech tags end or start at a quote. Only run the more expensive
            // name/action patterns next to that quote, once per side.
            val preTags = listOf(DIRECT_PRE, ACTION_PRE, DLG_PRE_REGEX).map {
                it.toPattern().matcher(ch).useTransparentBounds(true)
            }
            val postTags = listOf(DIRECT_POST, ACTION_POST, DLG_POST_REGEX).map {
                it.toPattern().matcher(ch)
            }
            fun recordTag(quote: Int, pre: Boolean, start: Int, end: Int) {
                for (tag in if (pre) preTags else postTags) {
                    tag.region(start, end)
                    val matched = if (pre) tag.find() else tag.lookingAt()
                    if (!matched) continue
                    val n = tag.group(1) ?: continue
                    if (!isCandidateName(n)) continue
                    rawCounts[n] = (rawCounts[n] ?: 0) + 1
                    chapSpread.getOrPut(n) { HashSet() }.add(ci)
                    accumulateNearGender(n, ch, tag.start(), nearFemale, nearMale)
                    if (pre && n !in sampleLines) {
                        QUOTE_REGEX.matchAt(ch, quote)?.groupValues?.get(1)?.let { q ->
                            if (q.length in 6..48) sampleLines[n] = "“$q”"
                        }
                    }
                    break
                }
            }
            var lastQuote = -1
            for (i in ch.indices) {
                val mark = ch[i]
                if (mark !in "“”「」\"") continue
                if (mark in "“「\"") {
                    var at = i - 1
                    while (at > lastQuote && ch[at].isWhitespace()) at--
                    if (at > lastQuote && ch[at] in "：:，,") {
                        recordTag(i, true, maxOf(lastQuote + 1, at - 32), i + 1)
                    }
                }
                if (mark in "”」\"") recordTag(i, false, i, minOf(ch.length, i + 40))
                lastQuote = i
            }
        }

        // 前缀熵归并：把 2 字真名（如“林渊”）后粘连的动词字（“林渊淡/林渊点”）并回真名
        val prefix2Suffixes = HashMap<String, MutableSet<Char>>()
        for ((name, cnt) in rawCounts) {
            if (name.length == 3 && cnt >= 2) {
                prefix2Suffixes.getOrPut(name.substring(0, 2)) { HashSet() }.add(name[2])
            }
        }

        val mergedCounts = HashMap<String, Int>()
        val mergedSpread = HashMap<String, MutableSet<Int>>()
        for ((name, cnt) in rawCounts) {
            var target = name
            if (name.length == 3) {
                val p2 = name.substring(0, 2)
                val p2Base = rawCounts[p2] ?: 0
                val distinctThirds = prefix2Suffixes[p2]?.size ?: 0
                if ((distinctThirds >= 4 && (p2Base >= 4 || name[2] in BAD_THIRD_CHARS)) ||
                    (p2Base >= 15 && name[2] in BAD_THIRD_CHARS)
                ) {
                    target = p2
                }
            }
            mergedCounts[target] = (mergedCounts[target] ?: 0) + cnt
            mergedSpread.getOrPut(target) { HashSet() }.addAll(chapSpread[name].orEmpty())
            if (target != name) {
                definitiveFemale[target] = (definitiveFemale[target] ?: 0) + (definitiveFemale[name] ?: 0)
                definitiveMale[target] = (definitiveMale[target] ?: 0) + (definitiveMale[name] ?: 0)
                nearFemale[target] = (nearFemale[target] ?: 0) + (nearFemale[name] ?: 0)
                nearMale[target] = (nearMale[target] ?: 0) + (nearMale[name] ?: 0)
            }
        }

        val minChapters = if (indicesToScan.size >= 10) 2 else 1
        val minCount = if (indicesToScan.size >= 10) 4 else 1

        val sortedNamed = mergedCounts.entries
            .filter { (n, cnt) -> cnt >= minCount && (mergedSpread[n]?.size ?: 0) >= minChapters }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { mergedSpread[it.key]?.size ?: 0 })
            .take(MAX_TOP_NAMED)

        val result = ArrayList<CharacterProfile>(sortedNamed.size + 3)
        // #0 固定旁白
        result.add(
            CharacterProfile(
                id = ID_NARRATOR,
                rankOrder = 0,
                canonicalName = CoreText.NARRATOR.fallback(),
                roleSummary = CoreText.NARRATOR_DESCRIPTION.fallback(),
                gender = VoiceGender.NEUTRAL,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "故事缓缓展开，夜色笼罩了远方的山谷。",
                colorHex = 0xFF64748B
            )
        )

        sortedNamed.forEachIndexed { idx, (name, cnt) ->
            val gender = inferGender(
                name = name,
                defF = definitiveFemale[name] ?: 0,
                defM = definitiveMale[name] ?: 0,
                nearF = nearFemale[name] ?: 0,
                nearM = nearMale[name] ?: 0,
                intro = introSnippets[name].orEmpty()
            )
            val summary = introSnippets[name]?.takeIf { it.isNotBlank() }
                ?: if (idx == 0) CoreText.MAIN_LEAD.fallback() else CoreText.MAIN_ROLE.fallback()
            result.add(
                CharacterProfile(
                    id = "char_${idx + 1}_$name",
                    rankOrder = idx + 1,
                    canonicalName = name,
                    roleSummary = summary,
                    gender = gender,
                    dialogueCount = cnt,
                    chaptersAppeared = mergedSpread[name]?.size ?: 1,
                    sampleLine = sampleLines[name] ?: "“这一战，绝不能退！”",
                    colorHex = PALETTE[idx % PALETTE.size]
                )
            )
        }

        // 兜底其他男声 / 其他女声（超出用户设定 Top-X 的龙套角色自动按性别归入）
        result.add(
            CharacterProfile(
                id = ID_OTHER_MALE,
                rankOrder = 998,
                canonicalName = CoreText.OTHER_MALE.fallback(),
                roleSummary = CoreText.EXTRA_MALE_DESCRIPTION.fallback(),
                gender = VoiceGender.MALE,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "“各位且慢，容老夫说一句公道话。”",
                colorHex = 0xFF0EA5E9
            )
        )
        result.add(
            CharacterProfile(
                id = ID_OTHER_FEMALE,
                rankOrder = 999,
                canonicalName = CoreText.OTHER_FEMALE.fallback(),
                roleSummary = CoreText.EXTRA_FEMALE_DESCRIPTION.fallback(),
                gender = VoiceGender.FEMALE,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "“公子留步，前面山路险峻，请多加小心。”",
                colorHex = 0xFFEC4899
            )
        )

        return CastScanReport(
            mode = CastAnalysisMode.FAST_ZERO_MODEL,
            totalChaptersScanned = indicesToScan.size,
            elapsedMs = System.currentTimeMillis() - t0,
            characters = result
        )
    }

    /**
     * 逐章精确拆解为「旁白 + 具体角色台词」剧本流，自动遵守用户设定的 Top-X (1~30) 分拆规则：
     *  - topX == 1: 全书所有台词统一归属旁白；
     *  - topX >= 2: 排名前 (topX - 1) 的实名角色保留独立 ID，其余角色自动按性别归入「其他男声 / 其他女声」。
     */
    fun parseChapterScript(
        paragraphs: List<String>,
        bookCharacters: List<CharacterProfile>,
        topX: Int
    ): List<ScriptLine> {
        if (SentenceSplitter.isMostlyLatin(paragraphs.take(60).joinToString(" ").take(6000))) {
            return EnglishCastScanner.parseChapterScript(paragraphs, bookCharacters, topX)
        }
        val clampedX = topX.coerceIn(1, MAX_TOP_NAMED)
        val narrator = bookCharacters.firstOrNull { it.id == ID_NARRATOR }
            ?: CharacterProfile(ID_NARRATOR, 0, CoreText.NARRATOR.fallback(), "", VoiceGender.NEUTRAL, 0, 1, "")
        val namedAll = bookCharacters.filter { it.rankOrder in 1..MAX_TOP_NAMED }.sortedBy { it.rankOrder }
        val activeNamedIds = namedAll.take((clampedX - 1).coerceAtLeast(0)).map { it.id }.toSet()
        val aliasToChar = HashMap<String, CharacterProfile>()
        namedAll.forEach { cp -> cp.aliases.forEach { al -> aliasToChar[al] = cp } }

        // 章内动态称谓绑定（例如“她名为顾淑琴”前后出现的“美妇”自动绑定到顾淑琴）
        val chapterAliasMap = HashMap<String, CharacterProfile>()
        var recentMale: CharacterProfile? = null
        var recentFemale: CharacterProfile? = null
        val recentSpeakers = ArrayDeque<CharacterProfile>()

        fun updateMentioned(text: String) {
            for (cp in namedAll) {
                if (text.contains(cp.canonicalName)) {
                    if (cp.gender == VoiceGender.FEMALE) recentFemale = cp
                    else if (cp.gender == VoiceGender.MALE) recentMale = cp
                    // 同一段落里出现称谓时建立章内绑定
                    if (cp.gender == VoiceGender.FEMALE) {
                        for (al in FEMALE_ALIAS_MAP) if (text.contains(al)) chapterAliasMap[al] = cp
                    } else if (cp.gender == VoiceGender.MALE) {
                        for (al in MALE_ALIAS_MAP) if (text.contains(al)) chapterAliasMap[al] = cp
                    }
                }
            }
        }

        fun resolveToTopX(charProfile: CharacterProfile?): Pair<String, String> {
            if (clampedX <= 1 || charProfile == null) return ID_NARRATOR to narrator.canonicalName
            if (charProfile.id in activeNamedIds) return charProfile.id to charProfile.canonicalName
            return when (charProfile.gender) {
                VoiceGender.FEMALE -> ID_OTHER_FEMALE to CoreText.FEMALE_WITH_NAME.text(charProfile.canonicalName)
                VoiceGender.MALE -> ID_OTHER_MALE to CoreText.MALE_WITH_NAME.text(charProfile.canonicalName)
                VoiceGender.NEUTRAL -> ID_NARRATOR to narrator.canonicalName
            }
        }

        val lines = ArrayList<ScriptLine>(paragraphs.size * 2)
        var order = 0

        for (pIdx in paragraphs.indices) {
            val para = paragraphs[pIdx]
            val quotes = if (clampedX == 1) emptyList() else QUOTE_REGEX.findAll(para).filterNot { match ->
                // Quoted labels and written words belong to the surrounding narration.
                val at = match.range.first
                val end = match.range.last + 1
                match.value.length <= 20 && (
                    narrativeLead.containsMatchIn(para.substring((at - 5).coerceAtLeast(0), at)) ||
                        narrativeTail.containsMatchIn(para.substring(end, (end + 6).coerceAtMost(para.length)))
                )
            }.toList()
            if (quotes.isEmpty()) {
                updateMentioned(para)
                for (seg in SentenceSplitter.splitForTts(para)) {
                    lines.add(
                        ScriptLine(
                            lineOrder = order++,
                            paragraphIndex = pIdx,
                            text = seg,
                            isDialogue = false,
                            characterId = ID_NARRATOR,
                            characterName = narrator.canonicalName,
                            detectedLang = SentenceSplitter.detectLanguageCode(seg)
                        )
                    )
                }
                continue
            }

            // Attribute each quote using only its adjacent narration. A name in the
            // dialogue itself is usually the listener, not a new speaker.
            var cursor = 0
            for ((index, qm) in quotes.withIndex()) {
                val before = para.substring(cursor, qm.range.first).trim()
                val after = para.substring(qm.range.last + 1, quotes.getOrNull(index + 1)?.range?.first ?: para.length).trim()
                updateMentioned(before)
                val speaker = detectQuoteSpeaker(
                    preQuoteText = before,
                    followingText = after,
                    prevPara = if (index == 0) paragraphs.getOrNull(pIdx - 1).orEmpty() else "",
                    nextPara = if (index == quotes.lastIndex) {
                        paragraphs.getOrNull(pIdx + 1)?.takeUnless { QUOTE_REGEX.containsMatchIn(it) }.orEmpty()
                    } else "",
                    namedAll = namedAll,
                    aliasToChar = aliasToChar,
                    chapterAliasMap = chapterAliasMap,
                    recentMale = recentMale,
                    recentFemale = recentFemale,
                    recentSpeakers = recentSpeakers
                )
                if (speaker != null) {
                    recentSpeakers.addLast(speaker)
                    if (recentSpeakers.size > 6) recentSpeakers.removeFirst()
                    if (speaker.gender == VoiceGender.FEMALE) recentFemale = speaker
                    else if (speaker.gender == VoiceGender.MALE) recentMale = speaker
                }
                val (finalId, finalName) = resolveToTopX(speaker)
                if (before.isNotEmpty()) {
                    for (seg in SentenceSplitter.splitForTts(before)) {
                        lines.add(
                            ScriptLine(order++, pIdx, seg, false, ID_NARRATOR, narrator.canonicalName, SentenceSplitter.detectLanguageCode(seg))
                        )
                    }
                }
                val dlgText = qm.groupValues[1].trim()
                if (dlgText.isNotEmpty()) {
                    for (seg in SentenceSplitter.splitForTts(dlgText)) {
                        lines.add(
                            ScriptLine(order++, pIdx, seg, true, finalId, finalName, SentenceSplitter.detectLanguageCode(seg))
                        )
                    }
                }
                cursor = qm.range.last + 1
            }
            if (cursor < para.length) {
                val tailNarr = para.substring(cursor).trim()
                if (tailNarr.isNotEmpty()) {
                    updateMentioned(tailNarr)
                    for (seg in SentenceSplitter.splitForTts(tailNarr)) {
                        lines.add(
                            ScriptLine(order++, pIdx, seg, false, ID_NARRATOR, narrator.canonicalName, SentenceSplitter.detectLanguageCode(seg))
                        )
                    }
                }
            }
        }
        return lines
    }

    private fun detectQuoteSpeaker(
        preQuoteText: String,
        followingText: String,
        prevPara: String,
        nextPara: String,
        namedAll: List<CharacterProfile>,
        aliasToChar: Map<String, CharacterProfile>,
        chapterAliasMap: Map<String, CharacterProfile>,
        recentMale: CharacterProfile?,
        recentFemale: CharacterProfile?,
        recentSpeakers: ArrayDeque<CharacterProfile>
    ): CharacterProfile? {
        fun matchExplicit(s: String): CharacterProfile? {
            if (s.isBlank()) return null
            // 优先匹配最靠近引号的实名角色
            var best: CharacterProfile? = null
            var bestPos = -1
            for (cp in namedAll) {
                val pos = s.lastIndexOf(cp.canonicalName)
                if (pos > bestPos) {
                    bestPos = pos
                    best = cp
                }
            }
            if (best != null) return best
            for ((al, cp) in aliasToChar) if (s.contains(al)) return cp
            for ((al, cp) in chapterAliasMap) if (s.contains(al)) return cp
            return null
        }

        // Look for the actor at a clause boundary. A later name can be the
        // person addressed, watched or handed an object, even across a comma.
        fun actor(text: String): CharacterProfile? {
            if (text.isBlank()) return null
            for (part in clauseBreak.split(text.takeLast(90)).asReversed()) {
                val clause = part.trim()
                if (clause.length < 2) continue
                var subject: CharacterProfile? = null
                for (candidate in namedAll) {
                    if (clause.startsWith(candidate.canonicalName) &&
                        candidate.canonicalName.length > (subject?.canonicalName?.length ?: 0)) subject = candidate
                }
                val cp = subject ?: continue
                val rest = clause.substring(cp.canonicalName.length)
                if (rest.startsWith("的") || rest.startsWith("和") || rest.startsWith("与")) continue
                if (actionStart.containsMatchIn(rest) || objectMarker.containsMatchIn(rest)) return cp
            }
            return null
        }

        fun speechSubject(tag: String): CharacterProfile? {
            if (!SPEECH_TAG.containsMatchIn(tag)) return null
            actor(tag)?.let { return it }
            // In a tag such as "陆川对沈若兰说", the name after 对 is the addressee.
            val subject = tag.substringBefore('对').substringBefore('向').substringBefore('跟')
            return matchExplicit(subject) ?: when {
                subject.startsWith("她") -> recentFemale
                subject.startsWith("他") -> recentMale
                else -> null
            }
        }

        val lead = preQuoteText.trimEnd('。', '！', '？', '；')
        val before = SENTENCE_END.split(lead).last().trim()
        // A colon introduces the next quote, so that tag belongs to the next turn.
        val postQuoteText = SENTENCE_END.split(followingText, limit = 2).first().trim()
            .takeUnless { it.endsWith('：') || it.endsWith(':') }.orEmpty()
        if (preQuoteText.lastOrNull() in listOf('：', ':', '，', ',')) {
            speechSubject(before)?.let { return it }
        } else if (preQuoteText.isEmpty() && (prevPara.endsWith('：') || prevPara.endsWith(':'))) {
            val intro = SENTENCE_END.split(prevPara).last().trim()
            (speechSubject(intro) ?: actor(intro))?.let { return it }
        }
        speechSubject(postQuoteText)?.let { return it }
        speechSubject(before)?.let { return it }
        if (before.isEmpty() && postQuoteText.isEmpty() && nextPara.isNotEmpty()) {
            val tag = SENTENCE_END.split(nextPara.take(18), limit = 2).first().trim()
            speechSubject(tag)?.let { return it }
        }

        actor(before)?.let { return it }
        if (preQuoteText.isBlank() && postQuoteText.isBlank() && prevPara.none { it in "“「\"" }) {
            val intro = SENTENCE_END.split(prevPara.trimEnd('。', '！', '？', '；')).last().trim()
            (speechSubject(intro) ?: actor(intro))?.let { return it }
        }

        // 1. 同行引号前实名或称谓
        matchExplicit(preQuoteText)?.let { return it }
        // 2. 同行引号前单字代词“她/他”（解决“说罢，她转头念道：‘渊儿，随我来。’”！）
        if (preQuoteText.contains('她') && recentFemale != null) return recentFemale
        if (preQuoteText.contains('他') && recentMale != null) return recentMale
        // 3. 同行引号后归属
        matchExplicit(postQuoteText)?.let { return it }
        // 4. 下一段开头后置归属（解决《九阳通天》第1章“夫人呀…” \n 秦衷转头安慰道）
        if (nextPara.isNotEmpty() && !nextPara.contains('“')) {
            val head = nextPara.take(18)
            matchExplicit(head)?.let { return it }
            if (head.startsWith("她") && recentFemale != null) return recentFemale
            if (head.startsWith("他") && recentMale != null) return recentMale
        }
        // 5. 上一段纯叙述主语承接
        if (prevPara.isNotEmpty() && !QUOTE_REGEX.containsMatchIn(prevPara)) {
            matchExplicit(prevPara.take(16))?.let { return it }
        }
        // 6. 双人交替连续对话奇偶轮询
        if (recentSpeakers.size >= 2) {
            val prev2 = recentSpeakers.elementAt(recentSpeakers.size - 2)
            val prev1 = recentSpeakers.last()
            if (prev2.id != prev1.id) return prev2
        }
        return recentSpeakers.lastOrNull()
    }

    private fun isCandidateName(name: String): Boolean {
        if (name.length in 3..4 && compoundSurname.matches(name.take(2))) {
            return name.drop(2).none { it in STOP_CHARS && it !in "小少一" }
        }
        if (name.length !in 2..3 || name[0] !in SURNAMES) return false
        if (name.length == 3 && name[0] !in STOP_CHARS) {
            if (name[1] in "小一二三四五六七八九十") return name[2] !in STOP_CHARS
            if (name[1] !in STOP_CHARS && name[2] == '一') return true
        }
        return name.none { it in STOP_CHARS }
    }

    private fun accumulateNearGender(
        name: String,
        ch: String,
        startIdx: Int,
        nearF: MutableMap<String, Int>,
        nearM: MutableMap<String, Int>
    ) {
        val s = (startIdx - 8).coerceAtLeast(0)
        val e = (startIdx + name.length + 14).coerceAtMost(ch.length)
        val seg = ch.substring(s, e)
        if (FEMALE_STRICT_CUES.any { seg.contains(it) }) {
            nearF[name] = (nearF[name] ?: 0) + 1
        }
        if (MALE_STRICT_CUES.any { seg.contains(it) }) {
            nearM[name] = (nearM[name] ?: 0) + 1
        }
    }

    private fun inferGender(
        name: String,
        defF: Int,
        defM: Int,
        nearF: Int,
        nearM: Int,
        intro: String
    ): VoiceGender {
        // 第 1 层：明确定义句一票定音（如“他叫林渊”“她名为顾淑琴”“师妹名为赵采莲”）
        var fScore = defF * 50.0
        var mScore = defM * 50.0
        if (intro.contains("她") || FEMALE_STRICT_CUES.any { intro.contains(it) }) fScore += 25.0
        if (intro.contains("他叫$name") || intro.contains("他名为$name") || MALE_STRICT_CUES.any { intro.contains(it) }) mScore += 25.0

        // 第 2 层：名字用字先验（稳定不受同场异性干扰）
        val given = name.substring(1)
        if (given.any { it in FEMALE_NAME_CHARS }) fScore += 12.0
        if (given.any { it in MALE_NAME_CHARS }) mScore += 12.0

        // 第 3 层：紧邻性别修饰语加权（封顶防止高频主角被同场异性淹没）
        fScore += nearF.coerceAtMost(10) * 1.5
        mScore += nearM.coerceAtMost(10) * 1.5

        return when {
            fScore > mScore + 1.0 -> VoiceGender.FEMALE
            mScore > fScore + 1.0 -> VoiceGender.MALE
            else -> VoiceGender.NEUTRAL
        }
    }

    private fun cleanSummarySnippet(raw: String): String {
        return raw.replace(Regex("""[\r\n\u3000\s]+"""), " ")
            .trim()
            .trimStart('，', '。', '！', '？', '、', '”', '“')
            .take(32)
    }
}
