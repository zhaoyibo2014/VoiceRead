package com.voiceread.desktop

import com.voiceread.desktop.Ui.*
import com.voiceread.book.ChineseTextNormalizer
import com.voiceread.tts.CustomVitsWithBertEngine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipFile
import javax.sound.sampled.*

internal class SystemVoice : AutoCloseable {
    private val command = requireNotNull(javaClass.getResource("/system-voice.ps1")).readText()
    private val encoded = Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_16LE))
    private val powershell = File(System.getenv("SystemRoot") ?: "C:\\Windows",
        "System32/WindowsPowerShell/v1.0/powershell.exe")
    private val process = ProcessBuilder(powershell.path, "-NoLogo", "-NoProfile", "-NonInteractive",
        "-EncodedCommand", encoded).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val input = process.outputStream.bufferedWriter(Charsets.US_ASCII)
    private val output = process.inputStream.bufferedReader(Charsets.US_ASCII)
    private val voices = try {
        decode(output.readLine() ?: throw ReaderError(VOICE_UNAVAILABLE)).lines().map { it.split('\t', limit = 2) }
    } catch (error: Exception) {
        close()
        throw error
    }

    fun select(text: String, sid: Int): Int {
        val chinese = text.any { it in '\u3400'..'\u9fff' }
        val language = if (chinese) "zh" else "en"
        val matches = voices.indices.filter { voices[it].first().startsWith(language, ignoreCase = true) }
        if (matches.isNotEmpty()) return matches[sid % matches.size]
        if (chinese) throw ReaderError(NEED_CHINESE)
        return sid % voices.size
    }

    fun name(index: Int): String = voices[index].joinToString("-")

    fun render(text: String, voiceIndex: Int, file: File) {
        input.write(listOf(voiceIndex.toString(), encode(file.absolutePath), encode(text)).joinToString(" "))
        input.newLine()
        input.flush()
        val reply = output.readLine() ?: throw ReaderError(SPEECH_EXITED)
        if (reply != "OK") {
            val detail = if (reply.startsWith("ERROR ")) decode(reply.removePrefix("ERROR ")) else reply
            throw ReaderError(NO_AUDIO, IllegalStateException(detail))
        }
    }

    override fun close() {
        runCatching { input.close() }
        process.destroy()
    }
    private fun encode(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun decode(s: String) = String(Base64.getDecoder().decode(s), Charsets.UTF_8)
}

internal class Voices(private val home: File, private val miliFolder: File = Mili.installedFolder()) : AutoCloseable {
    private var mili: Mili? = null
    private var engine: CustomVitsWithBertEngine? = null
    private var loaded = ""
    private var system: SystemVoice? = null
    private val cache = File(home, "audio").apply { mkdirs() }
    private var writes = 0

    private fun model(path: String): CustomVitsWithBertEngine {
        if (loaded != path || engine == null) {
            val next = CustomVitsWithBertEngine.load(path)
                ?: throw ReaderError(BERT_INIT_FAILED, IllegalStateException(CustomVitsWithBertEngine.lastError))
            engine?.release()
            engine = next
            loaded = path
        }
        return engine!!
    }

    fun importPack(zip: File): File {
        val models = File(home, "models").apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-256")
        zip.inputStream().buffered().use { source ->
            val buffer = ByteArray(65536)
            while (true) {
                val size = source.read(buffer)
                if (size < 0) break
                hash.update(buffer, 0, size)
            }
        }
        val destination = File(models, hash.digest().joinToString("") { "%02x".format(it) })
        if (!destination.isDirectory) {
            val stage = Files.createTempDirectory(models.toPath(), "import-").toFile()
            try {
                ZipFile(zip).use { archive ->
                    val files = archive.entries().asSequence().filterNot { it.isDirectory }.toList()
                    val bert = files.singleOrNull { it.name.substringAfterLast('/') == "bert_zh_int8.onnx" }
                        ?: throw ReaderError(BERT_MISSING)
                    val prefix = bert.name.removeSuffix("bert_zh_int8.onnx")
                    val allowed = setOf("bert_zh_int8.onnx", "melo_2female_bert_fp32.onnx", "melo_3spk_bert_fp32.onnx",
                        "vits_bert_fp32.onnx", "model.onnx", "bert_tokenizer/vocab.txt", "vocab.txt", "symbols.txt",
                        "opencpop-strict.txt", "custom_lexicon_patch.txt", "user_dict.txt", "g2p_assets/jieba_dict.txt",
                        "g2p_assets/jieba_hmm.txt", "g2p_assets/pypinyin_single.txt", "g2p_assets/pypinyin_phrases.txt",
                        "g2p_assets/tone_sandhi_words.txt")
                    var total = 0L
                    for (entry in files.filter { it.name.startsWith(prefix) }) {
                        val name = entry.name.removePrefix(prefix)
                        if (name !in allowed) continue
                        total += entry.size
                        if (entry.size !in 1..536870912L || total > 1073741824L) throw ReaderError(INVALID_SIZE)
                        val out = File(stage, name)
                        if (out.exists()) throw ReaderError(DUPLICATE)
                        out.parentFile.mkdirs()
                        archive.getInputStream(entry).use { stream -> Files.copy(stream, out.toPath()) }
                    }
                }
                if (!CustomVitsWithBertEngine.isSupportedDir(stage)) throw ReaderError(INCOMPLETE)
                Files.move(stage.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: java.util.zip.ZipException) {
                throw ReaderError(ZIP_UNREADABLE, e)
            } finally { stage.deleteRecursively() }
        }
        model(destination.path)
        return destination
    }

    fun wav(text: String, sid: Int, modelPath: String, mode: VoiceMode =
        if (modelPath.isBlank()) VoiceMode.WINDOWS else VoiceMode.DUAL): File {
        require(mode != VoiceMode.CAST)
        val useMili = mode.usesMili(text)
        val useModel = mode == VoiceMode.DUAL && modelPath.isNotEmpty() && text.any { it in '\u4e00'..'\u9fff' }
        var voiceIndex = 0
        val voice = if (useMili) Mili.VERSION + "-" + mode.name
        else if (useModel) File(modelPath).name + "-" + sid else {
            val active = system ?: SystemVoice().also { system = it }
            voiceIndex = active.select(text, sid)
            "windows-" + active.name(voiceIndex)
        }
        val target = File(cache, digest(("1|" + voice + "|" + text).toByteArray()) + ".wav")
        if (target.isFile && target.length() > 44) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        val tmp = Files.createTempFile(cache.toPath(), "voice-", ".tmp").toFile()
        try {
            if (useMili) {
                val active = mili ?: Mili.load(miliFolder).also { mili = it }
                active.render(text, mode, tmp)
            } else if (useModel) renderModel(model(modelPath), text, sid, tmp)
            else system!!.render(text, voiceIndex, tmp)
            if (tmp.length() <= 44) throw ReaderError(NO_AUDIO)
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
        if (writes++ % 24 == 0) {
            val files = cache.listFiles { f -> f.extension == "wav" }.orEmpty().sortedBy { it.lastModified() }
            var bytes = files.sumOf { it.length() }
            for (old in files) {
                if (bytes <= 600L * 1024 * 1024) break
                val size = old.length()
                if (old != target && old.delete()) bytes -= size
            }
        }
        return target
    }

    private fun renderModel(model: CustomVitsWithBertEngine, text: String, sid: Int, file: File) {
        val pcm = ByteArrayOutputStream()
        val result = model.synthesizeStream(ChineseTextNormalizer.normalizeForTts(text), speakerId = sid) { chunk ->
            for (sample in chunk) {
                val value = (sample.coerceIn(-1f, 1f) * 32767).toInt()
                pcm.write(value and 255)
                pcm.write((value shr 8) and 255)
            }
            true
        }
        if (result != 0 || pcm.size() == 0) {
            throw ReaderError(BERT_SYNTHESIS_FAILED, IllegalStateException(CustomVitsWithBertEngine.lastError))
        }
        val format = AudioFormat(model.sampleRate.toFloat(), 16, 1, true, false)
        AudioInputStream(ByteArrayInputStream(pcm.toByteArray()), format, pcm.size() / 2L).use {
            AudioSystem.write(it, AudioFileFormat.Type.WAVE, file)
        }
    }

    override fun close() {
        engine?.release()
        engine = null
        mili?.close()
        mili = null
        system?.close()
        system = null
    }
}
