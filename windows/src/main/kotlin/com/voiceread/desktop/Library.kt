package com.voiceread.desktop

import com.voiceread.desktop.Ui.*
import com.voiceread.book.EncodingDetector
import com.voiceread.book.EpubChapterLoader
import com.voiceread.book.SentenceSplitter
import com.voiceread.cast.BookScriptStore
import com.voiceread.cast.DirectorModel
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import com.voiceread.cast.VoiceGender
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

internal fun digest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal class Book(
    val title: String, val chapters: List<String>, private val scripts: BookScriptStore?,
    val paragraphs: (Int) -> List<String>
) {
    // Saved scripts contain stable character IDs but not gender. Reconstruct their original
    // roster only once. For an unprepared book, scan just the chapter being opened.
    private var preparedGenders: Map<String, VoiceGender>? = null
    private var genders = emptyMap<String, VoiceGender>()

    fun script(chapter: Int): List<ScriptLine> {
        scripts?.read(chapter)?.let { lines ->
            genders = preparedGenders ?: FastCastScanner.scanChapters(chapters.size) {
                paragraphs(it).joinToString("\n")
            }.characters.associate { it.id to it.gender }.also { preparedGenders = it }
            return lines
        }
        val text = paragraphs(chapter)
        val cast = FastCastScanner.scanChapters(1) { text.joinToString("\n") }.characters
        genders = cast.associate { it.id to it.gender }
        return FastCastScanner.parseChapterScript(text, cast, FastCastScanner.MAX_TOP_NAMED)
    }

    fun voice(line: ScriptLine, mode: VoiceMode): VoiceMode =
        mode.voice(line, genders[line.characterId])

    fun analyze(model: DirectorModel?, file: File?, checkStop: () -> Unit, progress: (Int) -> Unit) {
        val cast = FastCastScanner.scanChapters(chapters.size) {
            checkStop()
            paragraphs(it).joinToString("\n")
        }.characters
        if (model != null && cast.none { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }) {
            throw ReaderError(NO_CAST)
        }
        preparedGenders = cast.associate { it.id to it.gender }
        checkNotNull(scripts).prepare(cast, chapters.size, paragraphs, model, file, checkStop, progress)
    }

    companion object {
        fun open(file: File, home: File? = null): Book {
            val scripts = home?.let {
                val key = digest("${file.canonicalPath}|${file.length()}|${file.lastModified()}".toByteArray())
                BookScriptStore(File(it, "director-scripts/$key"))
            }
            if (!file.isFile) throw ReaderError(BOOK_MISSING)
            if (file.extension.equals("epub", true)) {
                val index = EpubChapterLoader.index(file)
                if (index.chapters.isEmpty()) throw ReaderError(EMPTY_EPUB)
                return Book(index.title, index.chapters.map { it.sourceTitle ?: CHAPTER(it.index + 1) }, scripts) {
                    EpubChapterLoader.readChapterParagraphs(file, index.chapters[it].zipEntryPath)
                }
            }
            if (!file.extension.equals("txt", true)) throw ReaderError(INVALID_BOOK)
            val titles = mutableListOf<String>()
            val sections = mutableListOf<List<String>>()
            var lines = mutableListOf<String>()
            var heading = BODY_TEXT()
            var title = heading
            var length = 0
            fun finish() {
                if (lines.isNotEmpty()) {
                    titles.add(title)
                    sections.add(lines)
                    lines = mutableListOf()
                    length = 0
                }
            }
            file.bufferedReader(EncodingDetector.detect(file)).useLines { source ->
                for (raw in source) {
                    val line = raw.trim().trimStart('\uFEFF').trim()
                    if (line.isEmpty()) continue
                    if (SentenceSplitter.isChapterHeading(line) || extraHeading.matches(line)) {
                        finish()
                        heading = line
                        title = heading
                    } else {
                        if (length >= 24000) {
                            finish()
                            title = CONTINUATION(heading, sections.size + 1)
                        }
                        lines.add(line)
                        length += line.length
                    }
                }
            }
            finish()
            if (sections.isEmpty()) throw ReaderError(EMPTY_TXT)
            return Book(file.nameWithoutExtension, titles, scripts) { sections[it] }
        }

        private val extraHeading = Regex("""(?:Chapter\s+\d+.{0,42}|序章|楔子|尾声|番外)""", RegexOption.IGNORE_CASE)
    }
}

/** Remember source paths and sentence positions without modifying imported books. */
internal class Library(val home: File) {
    private val stateFile = File(home, "library.properties")
    private val state = Properties().apply {
        if (stateFile.isFile) stateFile.inputStream().use { load(it) }
    }
    fun get(key: String, fallback: String = ""): String = state.getProperty(key, fallback)
    fun voiceMode(): VoiceMode {
        val selected = VoiceMode.entries.find { it.name == get("voiceMode") }
        if (selected != null) return selected
        // 1.0.2 saved a pack path, or an empty path for an explicit switch to Windows.
        return when {
            get("model").isNotBlank() -> VoiceMode.DUAL
            state.containsKey("model") -> VoiceMode.WINDOWS
            else -> VoiceMode.CAST
        }
    }

    fun books(): List<File> = state.stringPropertyNames().filter { it.startsWith("book.") }
        .map { File(get(it)) }.sortedBy { it.name.lowercase() }

    fun put(vararg entries: Pair<String, String>) {
        if (entries.all { get(it.first) == it.second }) return
        entries.forEach { (key, value) -> state.setProperty(key, value) }
        home.mkdirs()
        val temporary = Files.createTempFile(home.toPath(), "library-", ".tmp")
        try {
            Files.newOutputStream(temporary).use { state.store(it, "VoiceRead") }
            Files.move(temporary, stateFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
    fun remember(file: File): String {
        val path = file.canonicalPath
        val key = digest(path.toByteArray())
        put("book." + key to path, "recent" to path)
        return key
    }
}
