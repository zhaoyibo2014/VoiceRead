package com.voiceread.desktop

import com.voiceread.book.CoreText
import com.voiceread.book.L10n
import java.util.Locale
import java.util.Properties
import javax.swing.JComponent
import javax.swing.UIManager
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

internal enum class Language(val locale: Locale, val androidFolder: String) {
    EN(Locale.ENGLISH, "values"),
    HANS(Locale.SIMPLIFIED_CHINESE, "values-zh"),
    HANT(Locale.TRADITIONAL_CHINESE, "values-b+zh+Hant"),
    JA(Locale.JAPANESE, "values-ja"),
    KO(Locale.KOREAN, "values-ko"),
    ES(Locale.forLanguageTag("es"), "values-es");

    companion object {
        fun match(preferences: List<Locale>): Language {
            for (locale in preferences) {
                when (locale.language) {
                    "zh" -> return when (locale.script) {
                        "Hans" -> HANS
                        "Hant" -> HANT
                        else -> if (locale.country in setOf("TW", "HK", "MO")) HANT else HANS
                    }
                    "en" -> return EN
                    "ja" -> return JA
                    "ko" -> return KO
                    "es" -> return ES
                }
            }
            return EN
        }
    }
}

/** Read the user's ordered UI languages, independently of the Windows regional format. */
internal object WindowsLanguage {
    private external fun preferredTags(): String
    private external fun refreshInstalledName(name: String)

    fun syncApplicationName() {
        if (System.getProperty("os.name").startsWith("Windows")) {
            try {
                refreshInstalledName(Ui.APP_NAME())
            } catch (_: UnsatisfiedLinkError) {
                // The main window still works if the optional native bridge is unavailable.
            }
        }
    }

    fun nativePreferences(): List<Locale> {
        System.loadLibrary("voiceread_locale")
        return preferredTags().split(';').filter { it.isNotBlank() }.map { Locale.forLanguageTag(it) }
    }

    fun preferences(): List<Locale> {
        if (System.getProperty("os.name").startsWith("Windows")) {
            try {
                val native = nativePreferences()
                if (native.isNotEmpty()) return native
            } catch (_: UnsatisfiedLinkError) {
                // A development build can run without the packaged Windows library.
            }
        }
        return listOf(Locale.getDefault(Locale.Category.DISPLAY))
    }
}

internal class Messages(val language: Language) {
    private fun resource(path: String) = requireNotNull(javaClass.getResourceAsStream(path)) { path }

    private val shared = resource("/shared/${language.androidFolder}/strings.xml").use { stream ->
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val strings = factory.newDocumentBuilder().parse(stream).getElementsByTagName("string")
        (0 until strings.length).associate { i ->
            val node = strings.item(i) as Element
            node.getAttribute("name") to node.textContent.replace("\\'", "'").replace("\\n", "\n")
        }
    }
    private val desktop = Properties().apply {
        resource("/i18n/${language.locale.toLanguageTag()}.properties").reader(Charsets.UTF_8).use { load(it) }
    }

    fun core(key: CoreText): String = shared.getValue(key.name.lowercase())
    fun template(key: Ui): String {
        val name = key.name.lowercase()
        return desktop.getProperty(name) ?: shared.getValue(name)
    }

    fun format(key: Ui, vararg args: Any): String {
        val singular = if (args.firstOrNull() == 1) desktop.getProperty(key.name.lowercase() + ".one") else null
        val pattern = singular ?: template(key)
        return if (args.isEmpty()) pattern else pattern.format(language.locale, *args)
    }
}

internal object DesktopLocale {
    var messages = Messages(Language.match(listOf(Locale.getDefault(Locale.Category.DISPLAY))))
        private set

    // Call before constructing Swing widgets, including file choosers and option panes.
    fun install(language: Language) {
        if (messages.language != language) messages = Messages(language)
        // Swing delegates use both the general default and the component locale.
        // Leave the user's numeric and date formatting preferences intact.
        val format = Locale.getDefault(Locale.Category.FORMAT)
        Locale.setDefault(language.locale)
        Locale.setDefault(Locale.Category.FORMAT, format)
        JComponent.setDefaultLocale(language.locale)
        UIManager.getDefaults().defaultLocale = language.locale
        UIManager.put("FileChooser.cancelButtonText", Ui.CANCEL())
        UIManager.put("OptionPane.cancelButtonText", Ui.CANCEL())
        L10n.resources = messages::core
    }
}

internal enum class Ui {
    ENGINE_MILI, PER_CHARACTER, MILI_LINXI, MILI_SUQING, MILI_LUCHUAN,
    MILI_HINT, MILI_LOAD_FAILED, MILI_SYNTHESIS_FAILED, MILI_DEFAULT,
    APP_NAME, TAB_LIBRARY, TAB_VOICES, CACHE_CHAPTER, PAUSE, CANCEL, PACK_DIRECTOR, DIRECTOR_START_RULES,
    DIRECTOR_DETAILED, DIRECTOR_STANDARD, DIRECTOR_LIGHT, DIRECTOR_PROGRESS, DIRECTOR_FAILED,
    CHAPTER, NARRATOR, BOOK_UNREADABLE, ZIP_UNREADABLE, BERT_MISSING, BERT_INIT_FAILED, BERT_SYNTHESIS_FAILED,
    SELECT_BOOK, DROP_BOOK, PLAY, OPEN_BOOK, OPEN_FILE, FILE_MENU, IMPORT_PACK, READING_CHAPTER,
    CHAPTER_SELECTED, ANALYSIS_PAUSED, READING_PAUSED, USE_PREVIOUS, SELECT_FILE, DOWNLOAD_LINK,
    DIRECTOR_HINT, OPEN_BROWSER, OPEN_FIRST, ANALYZING, SCRIPT_SAVED, BOOK_FILTER, MODEL_FILTER,
    CHECKING_PACK, MODEL_READY, SYSTEM_VOICE, LOCAL_VOICES, OPENING, EMPTY_CHAPTER, BOOK_OPENED, DIALOGUE,
    CACHE_START, SPEECH_START, CACHE_PROGRESS, READ_PROGRESS, CACHED, READ_FINISHED,
    NO_CAST, BOOK_MISSING, EMPTY_EPUB, INVALID_BOOK, BODY_TEXT, CONTINUATION, EMPTY_TXT,
    VOICE_UNAVAILABLE, NEED_CHINESE, SPEECH_EXITED, INVALID_SIZE, DUPLICATE, INCOMPLETE,
    NO_AUDIO, AUDIO_UNAVAILABLE, FILE_ERROR, FAILED;

    operator fun invoke(vararg args: Any): String = DesktopLocale.messages.format(this, *args)
}

internal class ReaderError(key: Ui, cause: Throwable? = null) : Exception(key(), cause)
