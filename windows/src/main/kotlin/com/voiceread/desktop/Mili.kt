package com.voiceread.desktop

import com.sun.jna.Library as NativeLibrary
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.voiceread.book.SentenceSplitter
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import com.voiceread.cast.VoiceGender
import java.io.ByteArrayOutputStream
import java.io.File
import javax.sound.sampled.*

internal enum class VoiceMode(val label: Ui) {
    CAST(Ui.PER_CHARACTER), LINXI(Ui.MILI_LINXI), SUQING(Ui.MILI_SUQING), LUCHUAN(Ui.MILI_LUCHUAN),
    WINDOWS(Ui.SYSTEM_VOICE), DUAL(Ui.LOCAL_VOICES);

    fun usesMili(text: String): Boolean {
        val mandarin = text.any { it in '\u3400'..'\u9fff' } && text.none { it in '\u3040'..'\u30ff' || it in '\uac00'..'\ud7af' }
        return this != WINDOWS && this != DUAL &&
            (mandarin || text.none { it.isLetter() })
    }

    fun voice(line: ScriptLine, gender: VoiceGender?): VoiceMode {
        if (this != CAST) return this
        return when {
            !line.isDialogue || line.characterId == FastCastScanner.ID_NARRATOR -> LINXI
            line.characterId == FastCastScanner.ID_OTHER_FEMALE || gender == VoiceGender.FEMALE -> SUQING
            line.characterId == FastCastScanner.ID_OTHER_MALE || gender == VoiceGender.MALE -> LUCHUAN
            else -> LINXI
        }
    }
}

// This distribution targets 64-bit machines, where size_t is 8 bytes even on Windows.
internal interface MiliApi : NativeLibrary {
    fun chibi_tts_create_mandarin(voice: String, yomi: String, error: PointerByReference): Pointer?
    fun chibi_tts_synthesize_mandarin_wav(handle: Pointer, text: String, voice: Pointer?,
        speed: Float, pitch: Float, seed: Int, buffer: PointerByReference, size: LongByReference,
        error: PointerByReference): Int
    fun chibi_tts_free_buffer(buffer: Pointer, size: Long)
    fun chibi_tts_free_string(error: Pointer)
    fun chibi_tts_destroy(handle: Pointer)
}

internal class Mili private constructor(private val folder: File, private val api: MiliApi) : AutoCloseable {
    companion object {
        const val VERSION = "mili-v0.2.0-q8-yomi4-1"
        private const val YOMI = "mili-yomi-zh-q4_1.gguf"

        fun installedFolder() = File(File(Mili::class.java.protectionDomain.codeSource.location.toURI()).parentFile, "mili")

        fun load(folder: File): Mili = try {
            val manifest = checkNotNull(Mili::class.java.getResource("/mili/models.sha256"))
            manifest.readText().lines().filter { it.isNotBlank() }.forEach { row ->
                val (hash, name) = row.split("  ")
                val model = File(folder, name)
                check(model.length() in 1..6_000_000 && digest(model.readBytes()) == hash)
            }
            val lib = File(folder, System.mapLibraryName("chibi_tts_ffi"))
            check(lib.isFile && Native.SIZE_T_SIZE == 8)
            Mili(folder, Native.load(lib.absolutePath, MiliApi::class.java,
                mapOf(NativeLibrary.OPTION_STRING_ENCODING to "UTF-8")))
        } catch (e: Exception) {
            throw ReaderError(Ui.MILI_LOAD_FAILED, e)
        } catch (e: LinkageError) {
            throw ReaderError(Ui.MILI_LOAD_FAILED, e)
        }
    }

    private val handles = mutableMapOf<VoiceMode, Pointer>()

    private fun handle(voice: VoiceMode): Pointer = handles.getOrPut(voice) {
        val error = PointerByReference()
        try {
            val name = "mili-tts-zh-" + voice.name.lowercase() + "-q8_0.gguf"
            api.chibi_tts_create_mandarin(File(folder, name).absolutePath, File(folder, YOMI).absolutePath, error)
                ?: throw ReaderError(Ui.MILI_LOAD_FAILED)
        } finally {
            error.value?.let(api::chibi_tts_free_string)
        }
    }

    private fun renderChunk(handle: Pointer, text: String, pcm: ByteArrayOutputStream) {
        val output = PointerByReference()
        val size = LongByReference()
        val error = PointerByReference()
        try {
            val result = api.chibi_tts_synthesize_mandarin_wav(handle, text, null, 1f, 0f, 0, output, size, error)
            if (result != 0) {
                if (error.value?.getString(0, "UTF-8") == "input contains no speakable Mandarin text") {
                    pcm.write(ByteArray(12000))
                    return
                }
                throw ReaderError(Ui.MILI_SYNTHESIS_FAILED)
            }
            val buffer = output.value ?: throw ReaderError(Ui.MILI_SYNTHESIS_FAILED)
            check(size.value in 46..Int.MAX_VALUE.toLong())
            val bytes = buffer.getByteArray(0, size.value.toInt())
            AudioSystem.getAudioInputStream(bytes.inputStream()).use { audio ->
                check(audio.format.matches(FORMAT))
                audio.copyTo(pcm)
            }
        } finally {
            output.value?.let { api.chibi_tts_free_buffer(it, size.value) }
            error.value?.let(api::chibi_tts_free_string)
        }
    }

    private val FORMAT = AudioFormat(24000f, 16, 1, true, false)

    fun render(text: String, voice: VoiceMode, target: File) {
        try {
            val pcm = ByteArrayOutputStream()
            val handle = handle(voice)
            for (chunk in SentenceSplitter.splitForTts(text.replace('\u0000', ' '), maxChars = 60)) {
                renderChunk(handle, chunk, pcm)
            }
            if (pcm.size() == 0) pcm.write(ByteArray(12000))
            AudioInputStream(pcm.toByteArray().inputStream(), FORMAT, pcm.size() / 2L).use {
                AudioSystem.write(it, AudioFileFormat.Type.WAVE, target)
            }
        } catch (e: ReaderError) {
            throw e
        } catch (e: Exception) {
            throw ReaderError(Ui.MILI_SYNTHESIS_FAILED, e)
        } catch (e: LinkageError) {
            throw ReaderError(Ui.MILI_LOAD_FAILED, e)
        }
    }

    override fun close() {
        handles.values.forEach(api::chibi_tts_destroy)
        handles.clear()
    }
}
