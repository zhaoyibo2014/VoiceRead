package com.voiceread.desktop

import com.voiceread.book.CoreText
import com.voiceread.book.L10n
import com.voiceread.desktop.Ui.*
import java.io.File
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.swing.JComponent
import javax.swing.UIManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalizationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun displayLanguagePriorityScriptsAndRegions() {
        fun language(vararg tags: String) = Language.match(tags.map { Locale.forLanguageTag(it) })
        assertEquals(Language.EN, language())
        assertEquals(Language.EN, language("de-DE", "it-IT"))
        assertEquals(Language.EN, language("en-GB", "zh-CN"))
        assertEquals(Language.JA, language("de-DE", "ja-JP", "en"))
        assertEquals(Language.KO, language("ko-KR"))
        assertEquals(Language.ES, language("es-MX"))
        for (tag in listOf("zh", "zh-CN", "zh-SG", "zh-Hans-TW")) assertEquals(Language.HANS, language(tag))
        for (tag in listOf("zh-Hant", "zh-HK", "zh-MO", "zh-TW", "zh-Hant-CN")) assertEquals(Language.HANT, language(tag))
    }

    @Test fun allLanguagesHaveCompleteMessagesAndFormatArguments() {
        val english = Messages(Language.EN)
        val token = Regex("""%[0-9]+[$][sd]""")
        fun args(text: String) = token.findAll(text).map { it.value }.sorted().toList()
        for (lang in Language.entries) {
            val messages = Messages(lang)
            val brand = when (lang) {
                Language.HANS -> "声阅"
                Language.HANT -> "聲閱"
                else -> "VoiceRead"
            }
            assertEquals(brand, messages.template(APP_NAME))
            for (key in Ui.entries) {
                val actual = messages.template(key)
                assertTrue("$lang $key", actual.isNotBlank())
                assertEquals("$lang $key", args(english.template(key)), args(actual))
                for (n in listOf(1, 2)) {
                    val value = messages.format(key, n, 10)
                    assertFalse("$lang $key", token.containsMatchIn(value))
                }
            }
            for (key in CoreText.entries) {
                assertTrue("$lang $key", messages.core(key).isNotBlank())
                assertEquals("$lang $key", args(english.core(key)), args(messages.core(key)))
            }
        }
        assertEquals("Book opened · 1 chapter", english.format(BOOK_OPENED, 1))
        assertEquals("Libro abierto · 2 capítulos", Messages(Language.ES).format(BOOK_OPENED, 2))
        assertEquals("Opening 100%_本.txt…", english.format(OPENING, "100%_本.txt"))
    }

    @Test fun switchingLanguagesRelabelsSavedScriptsAndGeneratedHeadingsOnly() {
        val original = DesktopLocale.messages.language
        val general = Locale.getDefault()
        val display = Locale.getDefault(Locale.Category.DISPLAY)
        val format = Locale.getDefault(Locale.Category.FORMAT)
        val swing = JComponent.getDefaultLocale()
        val defaults = UIManager.getDefaults().defaultLocale
        val resources = L10n.resources
        try {
            DesktopLocale.install(Language.HANS)
            val source = temp.newFile("城市.txt").apply { writeText("陆川说：“早上好。”\n“你好。”沈若兰答道。") }
            val home = temp.root
            val library = Library(home)
            val key = library.remember(source)
            library.put("position.$key" to "0,1", "model" to "C:\\Models\\春天")
            val book = Book.open(source, home)
            book.analyze(null, null, {}, {})
            val saved = book.script(0)
            val epub = temp.newFile("春天.epub")
            ZipOutputStream(epub.outputStream()).use { zip ->
                fun entry(path: String, data: String) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(data.toByteArray())
                    zip.closeEntry()
                }
                entry("META-INF/container.xml", "<container><rootfile full-path='book.opf'/></container>")
                entry("book.opf", """<package><manifest><item id="a" href="a.xhtml"/><item id="b" href="b.xhtml"/></manifest>
                    <spine><itemref idref="a"/><itemref idref="b"/></spine></package>""")
                entry("a.xhtml", "<body><p>天亮了。</p></body>")
                entry("b.xhtml", "<body><h1>Chapter 2</h1><p>¡Hola!</p></body>")
            }
            for (lang in Language.entries) {
                DesktopLocale.install(lang)
                val reopened = Book.open(source, home)
                assertEquals("城市", reopened.title)
                assertEquals(listOf(BODY_TEXT()), reopened.chapters)
                assertEquals(listOf(CHAPTER(1), "Chapter 2"), Book.open(epub).chapters)
                val script = reopened.script(0)
                assertEquals(saved, script)
                assertEquals(NARRATOR(), speakerLabel(script.first { !it.isDialogue }))
                assertEquals(listOf("陆川", "沈若兰"), script.filter { it.isDialogue }.map(::speakerLabel))
                assertEquals(NARRATOR(), CoreText.NARRATOR.text())
                assertEquals("0,1", Library(home).get("position.$key"))
                assertEquals("C:\\Models\\春天", Library(home).get("model"))
                assertEquals(format, Locale.getDefault(Locale.Category.FORMAT))
                assertEquals(lang.locale, JComponent.getDefaultLocale())
                val missing = assertThrows(ReaderError::class.java) { Book.open(File(home, "missing.txt")) }
                assertEquals(BOOK_MISSING(), missing.message)
            }
        } finally {
            DesktopLocale.install(original)
            Locale.setDefault(general)
            Locale.setDefault(Locale.Category.DISPLAY, display)
            Locale.setDefault(Locale.Category.FORMAT, format)
            JComponent.setDefaultLocale(swing)
            UIManager.getDefaults().defaultLocale = defaults
            L10n.resources = resources
        }
    }
}
