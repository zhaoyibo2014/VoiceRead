package com.voiceread.cast

import com.voiceread.book.ChapterIndexEntry
import com.voiceread.book.SentenceSplitter
import com.voiceread.book.TxtChapterIndexer
import java.io.File
import java.nio.charset.Charset

/**
 * English fork: rule-based character and dialogue scanner for English-language fiction.
 * Needs no model and no extra memory.
 *
 * How it works:
 *  1. Characters are found from speech attributions next to quotations
 *     ("...," said Anna / Anna said, "..." / "...," Anna whispered).
 *  2. Gender is scored from titles (Mr., Mrs., Lady), a list of common first names, and the
 *     pronouns that follow each attribution.
 *  3. Each chapter is then split into narration and dialogue lines. The speaker of a quotation is
 *     taken from an attribution in the same paragraph, then from "he said" / "she said" pointing
 *     at the most recently mentioned man or woman, then from two speakers taking turns.
 *
 * This replaces the original scanner, which was built around Chinese surnames and speech verbs.
 */
object FastCastScanner {
    const val ID_NARRATOR = "narrator"
    const val ID_OTHER_MALE = "other_male"
    const val ID_OTHER_FEMALE = "other_female"
    const val MAX_TOP_NAMED = 30

    private const val NARRATOR_NAME = "Narrator"
    private const val UNLISTED_RANK = 500
    private val ID_UNSAFE = Regex("""[^A-Za-z0-9]+""")

    private val PALETTE = longArrayOf(
        0xFF4F46E5, 0xFFDB2777, 0xFF0284C7, 0xFF059669, 0xFFD97706,
        0xFF7C3AED, 0xFFE11D48, 0xFF0D9488, 0xFFEA580C, 0xFF2563EB,
        0xFF9333EA, 0xFF16A34A, 0xFFCA8A04, 0xFFDC2626, 0xFF0891B2
    )

    private const val VERBS =
        "(?:said|says|asked|asks|replied|answered|cried|shouted|whispered|muttered|murmured|exclaimed|" +
            "called|yelled|snapped|growled|sighed|laughed|added|continued|began|demanded|insisted|" +
            "suggested|agreed|admitted|explained|observed|remarked|repeated|returned|interrupted|" +
            "inquired|enquired|declared|announced|gasped|groaned|grumbled|hissed|screamed|shrieked|" +
            "sobbed|stammered|warned|wondered|mumbled|pleaded|begged|protested|retorted|responded|" +
            "roared|breathed|croaked|drawled|shrugged|grinned|smiled|nodded|went on|put in|" +
            "pointed out|called out|cried out|spoke up|chuckled|giggled|snorted|bellowed|barked|" +
            "promised|offered|urged|ordered|commanded|corrected|conceded|concluded|confessed|" +
            "complained|commented|mused|noted|objected|prompted|pressed|reminded|reported|scoffed|" +
            "sneered|sniffed|stated|teased|ventured|wailed|whimpered|whined)"

    private const val MALE_TITLES = "Mr|Sir|Lord|Master|Uncle|King|Prince|Father|Brother|Grandpa|Grandfather"
    private const val FEMALE_TITLES = "Mrs|Ms|Miss|Lady|Madam|Madame|Aunt|Auntie|Queen|Princess|Mother|Sister|Grandma|Grandmother"
    private const val OTHER_TITLES = "Dr|Doctor|Professor|Prof|Captain|Capt|Colonel|Major|General|Sergeant|Lieutenant|" +
        "Inspector|Detective|Officer|Judge|Reverend|President|Senator|Governor|Mayor|Chief|Coach|Nurse|Old|Young|Little"
    private const val TITLES = "(?:$MALE_TITLES|$FEMALE_TITLES|$OTHER_TITLES)"

    /** A capitalised word, allowing O'Brien, McKay and hyphenated names. */
    private const val CAP = "[A-Z][a-z]+(?:[-'’][A-Z]?[a-z]+)?"

    /** "Anna", "Anna Reyes", "Mr. Reyes", "Dr. Anna Reyes". */
    private const val NAME = "(?:$TITLES\\.?[ ]+)?$CAP(?:[ ]+$CAP)?"

    private const val OPEN_Q = "[“\"‘]"
    private const val CLOSE_Q = "[”\"’]"

    /** "...," said Anna.   /   "..." asked Mr. Reyes */
    private val POST_VERB_NAME = Regex("""$CLOSE_Q\s*$VERBS\s+($NAME)""")

    /** "...," Anna said. */
    private val POST_NAME_VERB = Regex("""$CLOSE_Q\s*($NAME)\s+(?:\w+ly\s+)?$VERBS\b""")

    /** Anna said, "..."   /   Anna turned to him and said, "..." */
    private val PRE_NAME_VERB = Regex("""\b($NAME)\b[^.!?“”"\n]{0,60}?\b$VERBS\b[^.!?“”"\n]{0,40}[,:]\s*$OPEN_Q""")

    /** Attributions inside one paragraph's narration (no quotation marks needed). */
    private val ATTR_VERB_NAME = Regex("""(?<!\b(?:he|He|she|She|they|They|we|We|you|You|I)\s)\b$VERBS\s+($NAME)""")
    private val ATTR_NAME_VERB = Regex("""\b($NAME)\s+(?:\w+ly\s+)?$VERBS\b""")
    /** A titled name opening a sentence: "Dr. Okafor opened one eye." */
    private val SUBJECT_AT_START = Regex("""^\s*($TITLES\.?[ ]+$CAP(?:[ ]+$CAP)?)\b""")
    /** Unnamed speakers: "said the old man," / "the driver said". */
    private val ATTR_VERB_THE = Regex("""\b$VERBS\s+(the\s+[A-Za-z]+(?:\s+[A-Za-z]+)?)\s*[,.;:!?]""")
    private val ATTR_THE_VERB = Regex("""\b([Tt]he\s+[A-Za-z]+(?:\s+[A-Za-z]+)?)\s+$VERBS\b""")
    private val MALE_NOUNS = Regex(
        """\b(?:man|boy|gentleman|father|husband|son|brother|uncle|king|prince|lord|waiter|policeman|""" +
            """fisherman|priest|monk|grandfather|landlord|butler|sailor|soldier)\b""",
        RegexOption.IGNORE_CASE
    )
    private val FEMALE_NOUNS = Regex(
        """\b(?:woman|girl|lady|mother|wife|daughter|sister|aunt|queen|princess|waitress|nurse|maid|""" +
            """grandmother|landlady|nun|widow|housekeeper)\b""",
        RegexOption.IGNORE_CASE
    )
    private val ATTR_HE = Regex("""\b(?:[Hh]e\s+(?:\w+ly\s+)?$VERBS|$VERBS\s+he)\b""")
    private val ATTR_SHE = Regex("""\b(?:[Ss]he\s+(?:\w+ly\s+)?$VERBS|$VERBS\s+she)\b""")

    private val DOUBLE_QUOTE = Regex("""[“"]([^“”"\n]{1,900})[”"]""")

    /** British style: ‘...’. The closing mark must not be followed by a letter, so "don’t" is safe. */
    private val SINGLE_QUOTE = Regex("""‘([^‘\n]{2,900}?)’(?![A-Za-z])""")

    private val MALE_PRONOUNS = Regex("""\b(?:he|him|his|himself)\b""", RegexOption.IGNORE_CASE)
    private val FEMALE_PRONOUNS = Regex("""\b(?:she|her|hers|herself)\b""", RegexOption.IGNORE_CASE)
    private val MALE_TITLE_REGEX = Regex("""^(?:$MALE_TITLES)\b""")
    private val FEMALE_TITLE_REGEX = Regex("""^(?:$FEMALE_TITLES)\b""")
    private val TITLE_PREFIX_REGEX = Regex("""^$TITLES\.?\s+""")

    /** Capitalised words that start sentences or follow speech verbs but are not names. */
    private val NOT_NAMES: Set<String> = (
        "He She It They We I You The A An And But Then There This That These Those What When Where Why How " +
            "Who Whom Whose Which Yes No Oh Ah Well Now So If As At In On Of To For With His Her Their My Your " +
            "Our Its Not Do Did Does Is Was Are Were Am Be Been Have Has Had Will Would Could Should Shall May " +
            "Might Must Can Let Come Go Look Please Thank Thanks God Lord Heaven One Two Three Some All Any " +
            "Nothing Everything Something Everyone Someone Nobody Anybody Everybody Somebody None Both Each " +
            "Either Neither Another Others Here Still Just Only Even Never Always Perhaps Maybe After Before " +
            "While Once Again Suddenly Finally Instead Meanwhile Later Soon Today Tomorrow Yesterday Tonight " +
            "Monday Tuesday Wednesday Thursday Friday Saturday Sunday January February March April June July " +
            "August September October November December Chapter Part Book Volume Prologue Epilogue Sir Madam " +
            "Mister Missus English French German Spanish Italian American British Christmas Easter"
        ).split(' ').toSet()

    private val FEMALE_NAMES: Set<String> = (
        "Mary Anna Anne Ann Emma Elizabeth Eliza Lizzy Lizzie Beth Jane Margaret Meg Maggie Sarah Sara Alice " +
            "Helen Ruth Dorothy Clara Catherine Katherine Kate Katie Kitty Lydia Charlotte Emily Amelia Sophia " +
            "Sophie Olivia Isabella Bella Ava Mia Grace Lily Lucy Ella Chloe Zoe Hannah Laura Julia Juliet Rose " +
            "Rosa Rachel Rebecca Becky Susan Sue Nancy Karen Linda Barbara Jessica Jennifer Jenny Amy Angela " +
            "Anita Diana Diane Eleanor Ellen Nell Nora Fiona Florence Frances Fanny Georgiana Harriet Hermione " +
            "Ginny Irene Isabel Jo Josephine Joan Joanna Judith Judy Louisa Louise Marianne Maria Marie Martha " +
            "Matilda Molly Polly Natalie Nina Penelope Penny Phoebe Rosalind Sally Sylvia Tess Tessa Victoria " +
            "Violet Wendy Agnes Agatha Bertha Bridget Caroline Carrie Cecilia Daisy Edith Elinor Elsie Esther " +
            "Eve Evelyn Hazel Ivy Mabel Maud Mildred Minnie Myra Pearl Winifred Abigail Madison Ashley Samantha " +
            "Megan Lauren Kayla Brianna Nicole Stephanie Michelle Melissa Amanda Kim Kimberly Lisa Sandra Donna " +
            "Carol Sharon Cynthia Deborah Debbie Pamela Heather Erin Shannon Kelly Christina Christine Andrea " +
            "Monica Veronica Claire Elena Leah Naomi Miriam Esme Astrid Freya Ingrid Maya Priya Aisha Fatima " +
            "Leila Yuki Mei Mother Mum Mom Mama Mamma Grandma Granny Nana"
        ).split(' ').toSet()

    private val MALE_NAMES: Set<String> = (
        "John James William Will Bill Billy Thomas Tom Tommy George Charles Charlie Henry Harry Edward Ed " +
            "Ned Ted Robert Rob Bob Bobby Richard Dick Rick Joseph Joe David Dave Michael Mike Daniel Dan " +
            "Danny Matthew Matt Mark Luke Paul Peter Pete Andrew Andy Simon Stephen Steven Steve Philip Phil " +
            "Samuel Sam Benjamin Ben Jacob Jake Jack Jonathan Nathan Nathaniel Nick Nicholas Alexander Alex " +
            "Arthur Albert Alfred Fred Frederick Frank Francis Walter Harold Howard Ralph Roger Ronald Ron " +
            "Raymond Ray Lawrence Larry Leonard Leo Louis Lewis Martin Maurice Oliver Oscar Patrick Pat " +
            "Percy Hugh Hugo Ian Isaac Ivan Jasper Jerome Jim Jimmy Julian Kevin Brian Bruce Carl Christopher " +
            "Chris Colin Dennis Derek Donald Don Douglas Doug Dudley Duncan Edgar Edmund Edwin Eric Ernest " +
            "Eugene Felix Gabriel Gary Geoffrey Gerald Gilbert Gordon Graham Greg Gregory Guy Neville Noah " +
            "Liam Mason Ethan Logan Lucas Elijah Aiden Jackson Sebastian Owen Caleb Ryan Tyler Brandon Justin " +
            "Kyle Jason Jeremy Aaron Adam Anthony Tony Timothy Tim Victor Vincent Wayne Zachary Zach Darcy " +
            "Bingley Sherlock Watson Holmes Fitzwilliam Heathcliff Rochester Dmitri Sergei Ahmed Omar Raj " +
            "Kenji Hiro Wei Marcus Marco Theo Theodore Max Miles Elliot Henrik Father Dad Daddy Papa Pa Grandpa Grandad"
        ).split(' ').toSet()

    // -------------------------------------------------------------------------------------
    // Whole-book scan
    // -------------------------------------------------------------------------------------

    /** Scans a local TXT book for its main characters, reading one chapter at a time. */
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

    fun scanChapters(
        chapterCount: Int,
        chapterTextProvider: (Int) -> String
    ): CastScanReport {
        val t0 = System.currentTimeMillis()
        val rawCounts = HashMap<String, Int>(512)
        val chapSpread = HashMap<String, MutableSet<Int>>(512)
        val sampleLines = HashMap<String, String>(256)
        val nearFemale = HashMap<String, Int>(256)
        val nearMale = HashMap<String, Int>(256)

        // Very long books are sampled: the opening chapters in full, then an even spread.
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

            fun record(rawName: String, matchStart: Int, matchEnd: Int, quoteBefore: Boolean) {
                val name = normalizeName(rawName) ?: return
                rawCounts[name] = (rawCounts[name] ?: 0) + 1
                chapSpread.getOrPut(name) { HashSet() }.add(ci)
                // pronouns in the narration that follows the attribution usually refer to the speaker
                val windowEnd = (matchEnd + 140).coerceAtMost(ch.length)
                val window = ch.substring(matchEnd.coerceAtMost(ch.length), windowEnd).substringBefore('\n')
                val narration = window.replace(DOUBLE_QUOTE, " ")
                val m = MALE_PRONOUNS.findAll(narration).count()
                val f = FEMALE_PRONOUNS.findAll(narration).count()
                if (m > f) nearMale[name] = (nearMale[name] ?: 0) + 1
                if (f > m) nearFemale[name] = (nearFemale[name] ?: 0) + 1
                if (name !in sampleLines) {
                    val quote = if (quoteBefore) {
                        // the quotation that ends exactly where the attribution starts
                        val from = (matchStart - 400).coerceAtLeast(0)
                        val window = ch.substring(from, (matchStart + 1).coerceAtMost(ch.length))
                        (DOUBLE_QUOTE.findAll(window) + SINGLE_QUOTE.findAll(window))
                            .firstOrNull { it.range.last == window.length - 1 }
                            ?.groupValues?.getOrNull(1)
                    } else {
                        DOUBLE_QUOTE.find(ch, (matchEnd - 1).coerceAtLeast(0))?.groupValues?.getOrNull(1)
                    }
                    val q = quote?.trim()?.trimEnd(',')
                    if (q != null && q.length in 12..110) sampleLines[name] = "“$q”"
                }
            }

            for (m in POST_VERB_NAME.findAll(ch)) record(m.groupValues[1], m.range.first, m.range.last + 1, true)
            for (m in POST_NAME_VERB.findAll(ch)) record(m.groupValues[1], m.range.first, m.range.last + 1, true)
            for (m in PRE_NAME_VERB.findAll(ch)) record(m.groupValues[1], m.range.first, m.range.last + 1, false)
        }

        // Merge "Anna" into "Anna Reyes" and "Reyes" into "Mr. Reyes" when there is one clear owner.
        val merged = mergeNameForms(rawCounts, chapSpread, nearFemale, nearMale, sampleLines)

        val minChapters = if (indicesToScan.size >= 10) 2 else 1
        val minCount = if (indicesToScan.size >= 10) 4 else 1

        val sortedNamed = merged.counts.entries
            .filter { (n, cnt) -> cnt >= minCount && (merged.spread[n]?.size ?: 0) >= minChapters }
            .sortedWith(
                compareByDescending<Map.Entry<String, Int>> { it.value }
                    .thenByDescending { merged.spread[it.key]?.size ?: 0 }
                    .thenBy { it.key }
            )
            .take(MAX_TOP_NAMED)

        val result = ArrayList<CharacterProfile>(sortedNamed.size + 3)
        result.add(
            CharacterProfile(
                id = ID_NARRATOR,
                rankOrder = 0,
                canonicalName = NARRATOR_NAME,
                roleSummary = "Narration, description and inner thoughts",
                gender = VoiceGender.NEUTRAL,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "The story begins quietly, as night settles over the far side of the valley.",
                colorHex = 0xFF64748B
            )
        )

        sortedNamed.forEachIndexed { idx, (name, cnt) ->
            val gender = inferGender(name, merged.nearFemale[name] ?: 0, merged.nearMale[name] ?: 0)
            val spread = merged.spread[name]?.size ?: 1
            val summary = when {
                idx == 0 -> "Speaks most often in this book"
                spread > 1 -> "Speaks in $spread chapters"
                else -> "Speaking character"
            }
            result.add(
                CharacterProfile(
                    id = "char_${idx + 1}_" + name.replace(ID_UNSAFE, "_"),
                    rankOrder = idx + 1,
                    canonicalName = name,
                    roleSummary = summary,
                    gender = gender,
                    dialogueCount = cnt,
                    chaptersAppeared = spread,
                    sampleLine = merged.samples[name] ?: "“I have something to say about that.”",
                    aliases = aliasesFor(name),
                    colorHex = PALETTE[idx % PALETTE.size]
                )
            )
        }

        result.add(
            CharacterProfile(
                id = ID_OTHER_MALE,
                rankOrder = 998,
                canonicalName = "Other male characters",
                roleSummary = "Minor male characters share this voice",
                gender = VoiceGender.MALE,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "“One moment, if you please. Let me say a word.”",
                colorHex = 0xFF0EA5E9
            )
        )
        result.add(
            CharacterProfile(
                id = ID_OTHER_FEMALE,
                rankOrder = 999,
                canonicalName = "Other female characters",
                roleSummary = "Minor female characters share this voice",
                gender = VoiceGender.FEMALE,
                dialogueCount = 0,
                chaptersAppeared = chapterCount,
                sampleLine = "“Mind the path ahead. It gets steep after the bridge.”",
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

    // -------------------------------------------------------------------------------------
    // Per-chapter script
    // -------------------------------------------------------------------------------------

    /**
     * Splits one chapter into narration and dialogue lines, following the Top-X setting:
     *  - topX == 1: the narrator reads everything;
     *  - topX >= 2: the first (topX - 1) named characters keep their own voice, and everyone else
     *    falls back to the shared "other male" / "other female" voices.
     */
    fun parseChapterScript(
        paragraphs: List<String>,
        bookCharacters: List<CharacterProfile>,
        topX: Int
    ): List<ScriptLine> {
        val clampedX = topX.coerceIn(1, MAX_TOP_NAMED)
        val narrator = bookCharacters.firstOrNull { it.id == ID_NARRATOR }
            ?: CharacterProfile(ID_NARRATOR, 0, NARRATOR_NAME, "", VoiceGender.NEUTRAL, 0, 1, "")
        val namedAll = bookCharacters.filter { it.rankOrder in 1..MAX_TOP_NAMED }.sortedBy { it.rankOrder }
        val activeNamedIds = namedAll.take((clampedX - 1).coerceAtLeast(0)).map { it.id }.toSet()

        // Every way a character can be referred to ("Anna Reyes", "Anna"), longest first. A short
        // form shared by two characters ("Reyes" for a husband and wife) is dropped as ambiguous.
        val formOwners = HashMap<String, MutableList<CharacterProfile>>()
        for (cp in namedAll) {
            val forms = (listOf(cp.canonicalName) + cp.aliases + aliasesFor(cp.canonicalName)).distinct()
            for (f in forms) formOwners.getOrPut(f) { ArrayList() }.add(cp)
        }
        val matchers: List<Pair<Regex, CharacterProfile>> = formOwners.entries
            .filter { it.value.size == 1 || it.key == it.value.first().canonicalName }
            .sortedByDescending { it.key.length }
            .map { Regex("""\b${Regex.escape(it.key)}\b""") to it.value.first() }

        var recentMale: CharacterProfile? = null
        var recentFemale: CharacterProfile? = null
        val recentSpeakers = ArrayDeque<CharacterProfile>()

        fun firstMention(text: String): Pair<Int, CharacterProfile>? {
            var best: Pair<Int, CharacterProfile>? = null
            for ((rx, cp) in matchers) {
                val pos = rx.find(text)?.range?.first ?: continue
                if (best == null || pos < best!!.first) best = pos to cp
            }
            return best
        }

        // A speaker who is named but is not in the cast list ("said the Porter", a one-scene
        // character) gets a temporary profile, so the line goes to the shared male/female voice
        // instead of being pinned on whoever spoke last.
        val unlisted = HashMap<String, CharacterProfile>()

        fun lookup(rawName: String): CharacterProfile? {
            val name = normalizeName(rawName) ?: return null
            firstMention(name)?.let { return it.second }
            return unlisted.getOrPut(name) {
                CharacterProfile(
                    id = "unlisted_" + name.replace(ID_UNSAFE, "_"),
                    rankOrder = UNLISTED_RANK,
                    canonicalName = name,
                    roleSummary = "",
                    gender = inferGender(name, 0, 0),
                    dialogueCount = 0,
                    chaptersAppeared = 1,
                    sampleLine = ""
                )
            }
        }

        fun unnamed(phrase: String): CharacterProfile? {
            val label = phrase.trim().replace(Regex("""\s+"""), " ").replaceFirstChar { it.lowercase() }
            // "the others", "the same" and similar are not people
            if (label.split(' ').size < 2 || label.split(' ').drop(1).any { it.replaceFirstChar { c -> c.uppercase() } in NOT_NAMES }) return null
            return unlisted.getOrPut(label) {
                val gender = when {
                    FEMALE_NOUNS.containsMatchIn(label) -> VoiceGender.FEMALE
                    MALE_NOUNS.containsMatchIn(label) -> VoiceGender.MALE
                    else -> VoiceGender.NEUTRAL
                }
                CharacterProfile("unlisted_" + label.replace(ID_UNSAFE, "_"), UNLISTED_RANK, label, "", gender, 0, 1, "")
            }
        }

        fun noteMentions(text: String) {
            // the most recently named man and woman are who "he said" / "she said" point back to
            lastMentionOfGender(text, matchers, VoiceGender.MALE)?.let { recentMale = it }
            lastMentionOfGender(text, matchers, VoiceGender.FEMALE)?.let { recentFemale = it }
        }

        fun resolveToTopX(charProfile: CharacterProfile?): Pair<String, String> {
            if (clampedX <= 1 || charProfile == null) return ID_NARRATOR to narrator.canonicalName
            if (charProfile.id in activeNamedIds) return charProfile.id to charProfile.canonicalName
            return when (charProfile.gender) {
                VoiceGender.FEMALE -> ID_OTHER_FEMALE to "Other female (${charProfile.canonicalName})"
                VoiceGender.MALE -> ID_OTHER_MALE to "Other male (${charProfile.canonicalName})"
                VoiceGender.NEUTRAL -> ID_NARRATOR to narrator.canonicalName
            }
        }

        val lines = ArrayList<ScriptLine>(paragraphs.size * 2)
        var order = 0

        fun addLines(text: String, pIdx: Int, isDialogue: Boolean, charId: String, charName: String) {
            for (seg in SentenceSplitter.splitForTts(text)) {
                lines.add(
                    ScriptLine(
                        lineOrder = order++,
                        paragraphIndex = pIdx,
                        text = seg,
                        isDialogue = isDialogue,
                        characterId = charId,
                        characterName = charName,
                        detectedLang = SentenceSplitter.detectLanguageCode(seg)
                    )
                )
            }
        }

        var previousParagraphWasDialogue = false

        for (pIdx in paragraphs.indices) {
            val para = paragraphs[pIdx]
            // With a single voice there is nothing to cast, so paragraphs are left whole. The
            // narrator then reads complete sentences instead of fragments cut at every quotation mark.
            val quotes = if (clampedX <= 1) emptyList() else findQuotes(para)
            if (quotes.isEmpty()) {
                noteMentions(para)
                addLines(para, pIdx, false, ID_NARRATOR, narrator.canonicalName)
                previousParagraphWasDialogue = false
                continue
            }

            // narration of this paragraph with the quotations blanked out
            val narration = StringBuilder(para)
            for (q in quotes) for (i in q.range) narration.setCharAt(i, ' ')
            val narrationText = narration.toString()

            // someone named in the lead-in ("Mrs. Whitlow came down the pier.") is who a following
            // "she said" refers to
            noteMentions(narrationText.substring(0, quotes.first().range.first))

            val speaker = detectParagraphSpeaker(
                narration = narrationText,
                quoteRanges = quotes.map { it.range },
                lookup = ::lookup,
                unnamed = ::unnamed,
                firstMention = ::firstMention,
                recentMale = recentMale,
                recentFemale = recentFemale,
                recentSpeakers = recentSpeakers,
                continuesConversation = previousParagraphWasDialogue
            )
            noteMentions(narrationText)
            if (speaker != null) {
                recentSpeakers.addLast(speaker)
                if (recentSpeakers.size > 6) recentSpeakers.removeFirst()
                if (speaker.gender == VoiceGender.FEMALE) recentFemale = speaker
                else if (speaker.gender == VoiceGender.MALE) recentMale = speaker
            }
            val (finalId, finalName) = resolveToTopX(speaker)

            var cursor = 0
            for (qm in quotes) {
                if (qm.range.first > cursor) {
                    val narrPart = para.substring(cursor, qm.range.first).trim()
                    if (hasSpeakableText(narrPart)) addLines(narrPart, pIdx, false, ID_NARRATOR, narrator.canonicalName)
                }
                val dlgText = qm.groupValues[1].trim()
                if (hasSpeakableText(dlgText)) addLines(dlgText, pIdx, true, finalId, finalName)
                cursor = qm.range.last + 1
            }
            if (cursor < para.length) {
                val tailNarr = para.substring(cursor).trim()
                if (hasSpeakableText(tailNarr)) addLines(tailNarr, pIdx, false, ID_NARRATOR, narrator.canonicalName)
            }
            previousParagraphWasDialogue = true
        }
        return lines
    }

    private fun findQuotes(para: String): List<MatchResult> {
        val doubles = DOUBLE_QUOTE.findAll(para).toList()
        if (doubles.isNotEmpty()) return doubles
        return SINGLE_QUOTE.findAll(para).toList()
    }

    private fun hasSpeakableText(text: String): Boolean = text.any { it.isLetterOrDigit() }

    private fun lastMentionOfGender(
        text: String,
        matchers: List<Pair<Regex, CharacterProfile>>,
        gender: VoiceGender
    ): CharacterProfile? {
        var bestPos = -1
        var best: CharacterProfile? = null
        for ((rx, cp) in matchers) {
            if (cp.gender != gender) continue
            val pos = rx.findAll(text).lastOrNull()?.range?.first ?: continue
            if (pos > bestPos) {
                bestPos = pos
                best = cp
            }
        }
        return best
    }

    private fun detectParagraphSpeaker(
        narration: String,
        quoteRanges: List<IntRange>,
        lookup: (String) -> CharacterProfile?,
        unnamed: (String) -> CharacterProfile?,
        firstMention: (String) -> Pair<Int, CharacterProfile>?,
        recentMale: CharacterProfile?,
        recentFemale: CharacterProfile?,
        recentSpeakers: ArrayDeque<CharacterProfile>,
        continuesConversation: Boolean
    ): CharacterProfile? {
        val firstQuoteStart = quoteRanges.first().first
        if (narration.isNotBlank()) {
            // 1. An explicit attribution with a name: "said Anna" / "Anna said". When there are
            //    several, the one closest to a quotation mark wins, so in
            //    "...," said Anna. Tom nodded.   the speaker is Anna, and in
            //    "...?" Tom asked Anna.          the speaker is Tom.
            fun gapToQuote(r: IntRange): Int = quoteRanges.minOf { q ->
                when {
                    r.last < q.first -> q.first - r.last
                    r.first > q.last -> r.first - q.last
                    else -> 0
                }
            }
            var best: CharacterProfile? = null
            var bestGap = Int.MAX_VALUE
            for (rx in listOf(ATTR_NAME_VERB, ATTR_VERB_NAME)) {
                for (m in rx.findAll(narration)) {
                    val cp = lookup(m.groupValues[1]) ?: continue
                    val gap = gapToQuote(m.range)
                    if (gap < bestGap) {
                        bestGap = gap
                        best = cp
                    }
                }
            }
            val he = ATTR_HE.containsMatchIn(narration)
            val she = ATTR_SHE.containsMatchIn(narration)
            val pronounGender = when {
                she && !he -> VoiceGender.FEMALE
                he && !she -> VoiceGender.MALE
                else -> null
            }
            // an unlisted speaker of unknown gender takes it from "he said" / "she said"
            fun withPronoun(cp: CharacterProfile): CharacterProfile =
                if (cp.rankOrder == UNLISTED_RANK && cp.gender == VoiceGender.NEUTRAL && pronounGender != null) {
                    cp.copy(gender = pronounGender)
                } else cp

            best?.let { return withPronoun(it) }
            // 1b. An unnamed speaker: "said the old man" / "the driver said".
            (ATTR_VERB_THE.find(narration) ?: ATTR_THE_VERB.find(narration))?.let { m ->
                unnamed(m.groupValues[1])?.let { return withPronoun(it) }
            }
            // 2. A named character acting just before the quotation: Anna looked up. "..."
            //    The subject is normally the first name in that last sentence. If "she said"
            //    follows and that character is a man, the pronoun rule below decides instead.
            val before = narration.substring(0, firstQuoteStart.coerceAtMost(narration.length)).trim()
            val lastSentence = SentenceSplitter.latinSentences(before).lastOrNull().orEmpty()
            val subject = firstMention(lastSentence)?.second
                ?: SUBJECT_AT_START.find(lastSentence)?.let { m -> lookup(m.groupValues[1]) }
            if (subject != null) {
                val candidate = withPronoun(subject)
                if (pronounGender == null || candidate.gender == pronounGender || candidate.gender == VoiceGender.NEUTRAL) {
                    return candidate
                }
            }
            // 3. A pronoun attribution: "he said" / "she asked".
            if (pronounGender == VoiceGender.FEMALE && recentFemale != null) return recentFemale
            if (pronounGender == VoiceGender.MALE && recentMale != null) return recentMale
            // 4. A named character acting right after it: "..." Anna looked away.
            val afterStart = (quoteRanges.first().last + 1).coerceAtMost(narration.length)
            val after = narration.substring(afterStart).trimStart()
            firstMention(after.take(60))?.let { return it.second }
        }
        // 5. Unattributed lines in a running conversation alternate between the last two speakers.
        if (continuesConversation && recentSpeakers.size >= 2) {
            val prev2 = recentSpeakers.elementAt(recentSpeakers.size - 2)
            val prev1 = recentSpeakers.last()
            if (prev2.id != prev1.id) return prev2
        }
        return if (continuesConversation) recentSpeakers.lastOrNull() else null
    }

    // -------------------------------------------------------------------------------------
    // Names
    // -------------------------------------------------------------------------------------

    /** Cleans a matched name: "Mr Reyes" -> "Mr. Reyes". Returns null for words that are not names. */
    internal fun normalizeName(raw: String): String? {
        val words = raw.trim().split(Regex("""\s+""")).toMutableList()
        if (words.isEmpty()) return null
        var title: String? = null
        val first = words[0].trimEnd('.')
        if (Regex("""^$TITLES$""").matches(first) && words.size >= 2) {
            title = first
            words.removeAt(0)
        }
        // a second capitalised word is often the start of the next sentence, not a surname
        while (words.size > 1 && words.last() in NOT_NAMES) words.removeAt(words.lastIndex)
        if (words.any { it in NOT_NAMES }) {
            // "Then Anna" -> "Anna"
            words.removeAll { it in NOT_NAMES }
        }
        if (words.isEmpty()) return null
        val body = words.joinToString(" ")
        if (body.length < 2) return null
        return if (title != null) "${abbreviateTitle(title)} $body" else body
    }

    private fun abbreviateTitle(title: String): String = when (title) {
        "Mr", "Mrs", "Ms", "Dr", "Prof", "Capt" -> "$title."
        else -> title
    }

    /** Shorter forms a character is also known by: "Anna Reyes" -> "Anna"; "Mr. Reyes" -> "Reyes". */
    internal fun aliasesFor(name: String): List<String> {
        val titled = TITLE_PREFIX_REGEX.containsMatchIn(name)
        val body = TITLE_PREFIX_REGEX.replace(name, "")
        val parts = body.split(' ').filter { it.isNotEmpty() }
        val out = ArrayList<String>(3)
        if (titled) {
            // "Uncle Ned" is called "Ned"; "Mr. Reyes" is called "Reyes"
            out.add(parts.last())
            if (name.contains('.')) out.add(name.replace(".", ""))
        } else if (parts.size >= 2) {
            out.add(parts.first())
        }
        return out.filter { it != name && it !in NOT_NAMES && it.length >= 2 }.distinct()
    }

    private class MergedNames(
        val counts: HashMap<String, Int>,
        val spread: HashMap<String, MutableSet<Int>>,
        val nearFemale: HashMap<String, Int>,
        val nearMale: HashMap<String, Int>,
        val samples: HashMap<String, String>
    )

    private fun mergeNameForms(
        rawCounts: Map<String, Int>,
        chapSpread: Map<String, MutableSet<Int>>,
        nearFemale: Map<String, Int>,
        nearMale: Map<String, Int>,
        sampleLines: Map<String, String>
    ): MergedNames {
        // A short form is folded into a longer form when exactly one longer form owns it.
        val owners = HashMap<String, MutableList<String>>()
        for (name in rawCounts.keys) {
            for (alias in aliasesFor(name)) owners.getOrPut(alias) { ArrayList() }.add(name)
        }
        val target = HashMap<String, String>()
        for (name in rawCounts.keys) {
            val longer = owners[name]?.distinct().orEmpty().filter { it != name }
            target[name] = if (longer.size == 1) longer.first() else name
        }
        // keep the form readers see most often as the display name
        val groups = rawCounts.keys.groupBy { target[it] ?: it }
        val counts = HashMap<String, Int>()
        val spread = HashMap<String, MutableSet<Int>>()
        val nf = HashMap<String, Int>()
        val nm = HashMap<String, Int>()
        val samples = HashMap<String, String>()
        for ((longName, members) in groups) {
            val all = (members + longName).distinct()
            val display = all.filter { it in rawCounts }.maxWithOrNull(
                compareBy<String> { rawCounts[it] ?: 0 }.thenBy { it.length }
            ) ?: longName
            // prefer the fuller form unless the short form is far more common
            val key = if ((rawCounts[longName] ?: 0) * 4 >= (rawCounts[display] ?: 0)) longName else display
            counts[key] = all.sumOf { rawCounts[it] ?: 0 }
            spread[key] = all.flatMapTo(HashSet()) { chapSpread[it].orEmpty() }
            nf[key] = all.sumOf { nearFemale[it] ?: 0 }
            nm[key] = all.sumOf { nearMale[it] ?: 0 }
            all.firstNotNullOfOrNull { sampleLines[it] }?.let { samples[key] = it }
        }
        return MergedNames(counts, spread, nf, nm, samples)
    }

    private fun inferGender(name: String, nearF: Int, nearM: Int): VoiceGender {
        var fScore = 0.0
        var mScore = 0.0
        if (FEMALE_TITLE_REGEX.containsMatchIn(name)) fScore += 50.0
        if (MALE_TITLE_REGEX.containsMatchIn(name)) mScore += 50.0

        val body = TITLE_PREFIX_REGEX.replace(name, "")
        val firstWord = body.substringBefore(' ')
        if (firstWord in FEMALE_NAMES) fScore += 12.0
        if (firstWord in MALE_NAMES) mScore += 12.0

        // pronouns that followed this character's attributions, capped so that one scene cannot
        // outvote a title or a well-known first name
        fScore += nearF.coerceAtMost(12) * 1.5
        mScore += nearM.coerceAtMost(12) * 1.5

        return when {
            fScore > mScore + 1.0 -> VoiceGender.FEMALE
            mScore > fScore + 1.0 -> VoiceGender.MALE
            else -> VoiceGender.NEUTRAL
        }
    }
}
