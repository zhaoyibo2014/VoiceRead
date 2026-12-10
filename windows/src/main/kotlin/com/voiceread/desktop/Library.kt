package com.voiceread.desktop

import com.voiceread.book.EncodingDetector
import com.voiceread.book.EpubChapterLoader
import com.voiceread.book.SentenceSplitter
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

internal fun digest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal class Book(val title: String, val chapters: List<String>, val paragraphs: (Int) -> List<String>) {
    fun script(chapter: Int): List<ScriptLine> =
        FastCastScanner.parseChapterScript(paragraphs(chapter), emptyList(), 2)

    companion object {
        fun open(file: File): Book {
            require(file.isFile) { "找不到这本书，请重新选择文件。" }
            if (file.extension.equals("epub", true)) {
                val index = EpubChapterLoader.index(file)
                require(index.chapters.isNotEmpty()) { "EPUB 没有可读取的章节。" }
                return Book(index.title, index.chapters.map { it.title }) {
                    EpubChapterLoader.readChapterParagraphs(file, index.chapters[it].zipEntryPath)
                }
            }
            require(file.extension.equals("txt", true)) { "请选择 TXT 或 EPUB 文件。" }
            val titles = mutableListOf<String>()
            val sections = mutableListOf<List<String>>()
            var lines = mutableListOf<String>()
            var title = "正文"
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
                        title = line
                    } else {
                        if (length >= 24000) {
                            finish()
                            title = title.substringBefore(" · ") + " · 续 " + (sections.size + 1)
                        }
                        lines.add(line)
                        length += line.length
                    }
                }
            }
            finish()
            require(sections.isNotEmpty()) { "TXT 没有可读取的正文。" }
            return Book(file.nameWithoutExtension, titles) { sections[it] }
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
