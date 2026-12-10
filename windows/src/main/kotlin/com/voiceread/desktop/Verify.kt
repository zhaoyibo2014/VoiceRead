package com.voiceread.desktop

import java.io.File
import java.nio.file.Files
import javax.sound.sampled.AudioSystem
import javax.swing.SwingUtilities

/** Exercise the installed launcher, native runtime, packaged voices and desktop UI on Windows CI. */
internal fun verifyInstallation(report: File) {
    val temp = Files.createTempDirectory("VoiceRead-check-").toFile()
    try {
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
        report.writeText("PASS: Windows launcher, desktop UI, TXT import, resume, ONNX Runtime, SAPI audio, WAV cache")
    } catch (failure: Throwable) {
        report.writeText(failure.stackTraceToString())
        throw failure
    } finally { temp.deleteRecursively() }
}
