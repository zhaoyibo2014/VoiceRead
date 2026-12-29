package com.voiceread.cast

import java.io.Closeable
import java.io.File

/** Only the explicit full-book analysis path creates a model session. */
class LocalDirector(model: DirectorModel, file: File, checkStop: () -> Unit = {}) : Closeable {
    private external fun open(path: ByteArray): Long
    private external fun classify(handle: Long, prompt: ByteArray, count: Int): Int
    private external fun release(handle: Long)
    private var handle: Long

    init {
        model.verify(file, checkStop)
        try {
            System.loadLibrary("voiceread_director")
            handle = open(file.absolutePath.toByteArray())
        } catch (e: UnsatisfiedLinkError) {
            throw IllegalStateException("Director runtime unavailable", e)
        }
    }

    @Synchronized
    fun choose(prompt: String, choices: Int): Int {
        check(handle != 0L)
        return classify(handle, prompt.toByteArray(), choices)
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) release(handle)
        handle = 0L
    }
}

object DialogueDirector {
    private val reverseTag = Regex("""^(?:said|asked|replied)\s+""", RegexOption.IGNORE_CASE)
    private val directTag = Regex("""(?:说|问|答|道|喊|說|問|回答|說道|said|asked|replied)\s*[：:，,。.]?$""", RegexOption.IGNORE_CASE)

    fun refine(
        lines: List<ScriptLine>, characters: List<CharacterProfile>,
        checkStop: () -> Unit = {}, choose: (String, Int) -> Int
    ): List<ScriptLine> {
        val people = characters.filter { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }
        if (people.isEmpty()) return lines
        val result = lines.toMutableList()
        for ((index, line) in lines.withIndex()) {
            if (!line.isDialogue) continue
            checkStop()
            // TTS may split one quotation into multiple phrases. Carry the
            // first assignment through the rest of the same turn.
            val previous = lines.getOrNull(index - 1)
            if (previous?.isDialogue == true && previous.paragraphIndex == line.paragraphIndex &&
                previous.characterId == line.characterId) {
                val speaker = result[index - 1]
                result[index] = line.copy(characterId = speaker.characterId, characterName = speaker.characterName)
                continue
            }
            val lead = previous?.takeIf { !it.isDialogue && (it.paragraphIndex == line.paragraphIndex ||
                it.text.endsWith('：') || it.text.endsWith(':')) }?.text.orEmpty()
            val after = lines.getOrNull(index + 1)?.takeIf {
                !it.isDialogue && !it.text.endsWith('：') && !it.text.endsWith(':')
            }?.text.orEmpty()
            // Keep explicit rule assignments on either side of the quotation.
            val nameInTag = people.firstOrNull { it.id == line.characterId }?.canonicalName
            if (nameInTag != null && (
                (directTag.containsMatchIn(lead) && lead.takeLast(40).contains(nameInTag)) ||
                ((directTag.containsMatchIn(after) || reverseTag.containsMatchIn(after)) && after.take(40).contains(nameInTag))
            )) continue

            // In a direct question followed by an untagged answer, the name
            // being addressed is stronger evidence than a model prediction.
            val question = result.getOrNull(index - 1)
            if (question?.isDialogue == true && (question.text.endsWith('？') || question.text.endsWith('?')) &&
                question.paragraphIndex != line.paragraphIndex) {
                val name = question.text.substringBefore('，').substringBefore(',').trim()
                val reply = people.singleOrNull { it.canonicalName == name && it.id != question.characterId }
                val tail = lines.getOrNull(index + 1)
                if (reply != null && (tail == null || tail.paragraphIndex != line.paragraphIndex)) {
                    result[index] = line.copy(characterId = reply.id, characterName = reply.canonicalName)
                    continue
                }
            }

            val start = (index - 5).coerceAtLeast(0)
            val end = (index + 3).coerceAtMost(lines.size)
            val context = result.subList(start, end).joinToString("") { it.text }
            val recent = result.subList(start, index).asReversed().map { it.characterId }
            val candidates = people.sortedByDescending {
                (if (context.contains(it.canonicalName)) 10 else 0) +
                    (if (it.id == line.characterId) 5 else 0) + (if (it.id in recent) 3 else 0)
            }.take(8)
            val prompt = buildString {
                append("<|im_start|>system\n从小说中找出★标记台词的说话人。问句和答句通常由不同的人说。只能回答一个选项字母。<|im_end|>\n<|im_start|>user\n")
                candidates.forEachIndexed { i, cp ->
                    append('A' + i).append(' ').append(cp.canonicalName.take(32).replace('<', '＜')).append('\n')
                }
                append("X 其他或不确定\n")
                for (i in start until end) {
                    val part = result[i]
                    if (i == index) append('★')
                    if (i < index && part.isDialogue && candidates.any { it.id == part.characterId }) {
                        append(part.characterName.take(32).replace('<', '＜')).append('：')
                    }
                    val text = part.text.take(if (i == index) 120 else 56).replace('<', '＜').replace('★', ' ')
                    append(if (part.isDialogue) "“$text”" else text).append('\n')
                }
                append("谁说了“").append(line.text.take(120).replace('<', '＜')).append("”？请选择最可能的说话人。")
                append("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n")
            }
            val choice = choose(prompt, candidates.size)
            val selected = candidates.getOrNull(choice) ?: continue
            result[index] = line.copy(characterId = selected.id, characterName = selected.canonicalName)
        }
        return result
    }
}
