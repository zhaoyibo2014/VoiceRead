package com.voiceread.app

import com.voiceread.app.data.BookChapterEntity
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.localized
import com.voiceread.app.ui.screens.localizedSize
import com.voiceread.book.CoreText
import com.voiceread.book.L10n
import com.voiceread.cast.FastCastScanner
import com.voiceread.tts.DspPreset
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LocalizationTest {
    private fun elements(file: File): List<Element> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.documentElement.childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private fun strings(dir: File) = elements(File(dir, "strings.xml")).associateBy { it.getAttribute("name") }

    @Test fun declaredLanguagesHaveCompleteCatalogsAndMatchingFormatArguments() {
        val resources = File("src/main/res")
        val qualifiers = elements(File(resources, "xml/locales_config.xml")).map {
            when (val tag = it.getAttribute("android:name")) {
                "en" -> "values"
                "zh-Hans" -> "values-zh"
                else -> if ('-' in tag) "values-b+${tag.replace('-', '+')}" else "values-$tag"
            }
        }
        val format = Regex("""%[0-9]+[$](?:0[0-9]+)?(?:[.][0-9]+)?[sdf]|%%""")
        fun arguments(text: String) = format.findAll(text).map { it.value }.toSet()

        for (root in listOf(resources, File("../core-tts-native/src/main/res"))) {
            val defaults = strings(File(root, "values"))
            for (qualifier in qualifiers) {
                val localized = strings(File(root, qualifier))
                assertEquals("$root/$qualifier", defaults.keys, localized.keys)
                for ((name, entry) in localized) {
                    val label = "$qualifier/$name"
                    val default = defaults.getValue(name)
                    assertEquals(label, default.tagName, entry.tagName)
                    val expected = arguments(default.textContent)
                    val items = entry.getElementsByTagName("item")
                    val forms = if (items.length == 0) listOf(entry.textContent)
                        else (0 until items.length).map { items.item(it).textContent }
                    for (form in forms) {
                        assertTrue(label, form.isNotBlank())
                        assertEquals(label, expected, arguments(form))
                    }
                }
            }
        }
    }

    @Test fun builtInSpeechFollowsTheInterfaceLanguage() {
        val voices = mapOf(
            "values" to listOf("Linxi", "Suqing", "Luchuan"),
            "values-zh" to listOf("林溪", "苏晴", "陆川"),
            "values-b+zh+Hant" to listOf("林溪", "蘇晴", "陸川"),
            "values-ja" to listOf("林溪", "蘇晴", "陸川"),
            "values-ko" to listOf("린시", "쑤칭", "루촨"),
            "values-es" to listOf("Linxi", "Suqing", "Luchuan")
        )
        val catalogs = voices.keys.associateWith { strings(File("src/main/res/$it")) }
        for ((folder, names) in voices) {
            val catalog = catalogs.getValue(folder)
            val labels = listOf("mili_linxi", "mili_suqing", "mili_luchuan").map { catalog.getValue(it).textContent }
            assertEquals(folder, names, labels)
            assertTrue(folder, labels.all { it in catalog.getValue("mili_hint").textContent })
            assertEquals("01:05 / 15", String.format(Locale.US, catalog.getValue("overlay_time").textContent, 1, 5, 15).take(10))
        }
        for (key in listOf("library_empty_hint", "mili_hint", "mili_load_failed", "mili_synthesis_failed")) {
            assertEquals(key, voices.size, catalogs.values.map { it.getValue(key).textContent }.distinct().size)
        }
        assertEquals("16,34 MiB", "16.34 MiB".localizedSize(Locale.forLanguageTag("es-ES")))
        assertEquals("~1.51 GB", "~1.51 GB".localizedSize(Locale.JAPAN))
    }

    @Test fun launcherAndVideoPlatformsUseTheLocalizedBrandNames() {
        val manifest = elements(File("src/main/AndroidManifest.xml"))
        val app = manifest.single { it.tagName == "application" }
        assertEquals("@string/app_name", app.getAttribute("android:label"))
        val expected = mapOf(
            "values" to "VoiceRead", "values-zh" to "声阅", "values-b+zh+Hant" to "聲閱",
            "values-ja" to "VoiceRead", "values-ko" to "VoiceRead", "values-es" to "VoiceRead"
        )
        for ((folder, name) in expected) {
            val strings = strings(File("src/main/res/$folder"))
            val chinese = folder.contains("zh")
            assertEquals(folder, name, strings.getValue("app_name").textContent)
            assertEquals(folder, if (chinese) "抖音" else "Douyin", strings.getValue("video_douyin").textContent)
            assertEquals(folder, if (chinese) "B站" else "Bilibili", strings.getValue("video_bilibili").textContent)
        }
    }

    @Test fun oldLibraryLabelsFollowLocaleWithoutChangingTheBookOrVoice() {
        val narrator = BookCharacterEntity(
            "book", FastCastScanner.ID_NARRATOR, 0, "旁白", "全书叙述、场景与心理描写",
            "NEUTRAL", 0, 1, "", "voice"
        )
        val named = narrator.copy(characterId = "char_1", rankOrder = 1, canonicalName = "花子",
            roleSummary = "花子住在東京。", sampleLine = "おはよう！")
        val title = BookChapterEntity("book", 0, "Chapter 1", 0, 0, "one.xhtml")
        val previous = L10n.resources
        try {
            for (qualifier in listOf("values", "values-ja", "values-es", "values-zh", "values-b+zh+Hant", "values-ko")) {
                val catalog = strings(File("src/main/res/$qualifier"))
                L10n.resources = { catalog.getValue(it.name.lowercase()).textContent }
                val display = narrator.localized()
                assertEquals(CoreText.NARRATOR.text(), display.canonicalName)
                assertEquals(CoreText.NARRATOR_DESCRIPTION.text(), display.roleSummary)
                assertEquals("voice", display.assignedVoiceId)
                assertEquals(named, named.localized())
                assertEquals(title, title.localized())
                assertEquals(CoreText.CHAPTER.text(1), title.copy(title = "").localized().title)
                assertEquals(CoreText.DSP_WARM.text(), DspPreset.WARM_GUARD.displayName)
            }
        } finally {
            L10n.resources = previous
        }
    }
}
