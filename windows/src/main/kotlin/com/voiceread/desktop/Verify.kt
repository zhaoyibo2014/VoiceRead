package com.voiceread.desktop

import java.io.File
import java.awt.Container
import java.nio.file.Files
import javax.sound.sampled.AudioSystem
import javax.swing.SwingUtilities
import javax.swing.JButton

/** Exercise the resource paths inside the installed JAR and the platform look and feel. */
internal fun verifyDesktopLanguages(home: File) {
    fun checkLayout(parent: Container) {
        for (component in parent.components) {
            if (component is JButton && !component.text.isNullOrEmpty()) {
                check(component.width >= component.preferredSize.width &&
                    component.x + component.width <= parent.width &&
                    component.y + component.height <= parent.height) { component.text }
            }
            if (component is Container) checkLayout(component)
        }
    }
    val original = DesktopLocale.messages.language
    try {
        for (language in Language.entries) {
            DesktopLocale.install(language)
            val window = Reader(Library(home))
            try {
                window.pack()
                window.size = window.minimumSize
                window.validate()
                check(window.title == Ui.APP_NAME())
                check(window.jMenuBar.getMenu(2).text == Ui.PACK_DIRECTOR())
                val picker = filePicker(Ui.OPEN_BOOK, Ui.BOOK_FILTER(), "txt", "epub")
                check(picker.locale == language.locale && picker.approveButtonText == Ui.OPEN_FILE())
                checkLayout(window.contentPane)
            } finally { window.dispose() }
        }
    } finally { DesktopLocale.install(original) }
}

/** Exercise the installed launcher, native runtime, packaged voices and desktop UI on Windows CI. */
internal fun verifyInstallation(report: File) {
    val temp = Files.createTempDirectory("VoiceRead-check-").toFile()
    try {
        System.loadLibrary("voiceread_director")
        val languages = WindowsLanguage.nativePreferences()
        check(languages.isNotEmpty() && Language.match(languages) == DesktopLocale.messages.language)
        SwingUtilities.invokeAndWait { verifyDesktopLanguages(temp) }
        val source = File(temp, "示例.txt").apply { writeText("第一章 春天\n天亮了。“早安！”") }
        val book = Book.open(source)
        val lines = book.script(0)
        check(lines.map { it.isDialogue } == listOf(false, true))
        val library = Library(temp)
        val key = library.remember(source)
        library.put("position." + key to "0,1")
        check(Library(temp).get("position." + key) == "0,1")
        ai.onnxruntime.OrtEnvironment.getEnvironment()
        Voices(temp).use { voices ->
            for ((index, text) in listOf("The morning began.", "Good morning!").withIndex()) {
                val wav = voices.wav(text, index, "")
                AudioSystem.getAudioInputStream(wav).use { check(it.frameLength > 1000) }
                check(voices.wav(text, index, "") == wav)
            }
        }
        lateinit var reader: Reader
        SwingUtilities.invokeAndWait { reader = Reader(library).apply { isVisible = true } }
        try {
            var restored = false
            for (attempt in 1..100) {
                SwingUtilities.invokeAndWait { restored = reader.hasPosition(0, 1) }
                if (restored) break
                Thread.sleep(50)
            }
            check(restored) { "Book did not reopen at the saved sentence" }
        } finally { SwingUtilities.invokeAndWait { reader.dispose() } }
        report.writeText("PASS: Windows launcher, six UI languages, director DLL, TXT import, resume, ONNX Runtime, SAPI audio, WAV cache")
    } catch (failure: Throwable) {
        report.writeText(failure.stackTraceToString())
        throw failure
    } finally { temp.deleteRecursively() }
}
