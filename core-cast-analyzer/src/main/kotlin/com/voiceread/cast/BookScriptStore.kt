package com.voiceread.cast

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** One archive per book. A reader only sees a complete pass, never half a new cast. */
class BookScriptStore(private val folder: File) {
    private val active get() = File(folder, "current")
    private val pending get() = File(folder, "pending")
    private fun version(file: File) = runCatching { file.readText() }.getOrNull()
        ?.takeIf { it.matches(Regex("[a-z0-9_]+-[0-9a-f]{64}")) }

    val activeMode get() = version(active)?.substringBefore('-')
    val pendingMode get() = version(pending)?.substringBefore('-')
    fun savedProgress(mode: String): Int {
        val key = version(pending)?.takeIf { it.substringBefore('-') == mode } ?: return 0
        return File(folder, key).list()?.count { it.endsWith(".gz") } ?: 0
    }

    private fun write(file: File, action: (File) -> Unit) {
        val temp = File.createTempFile("chapter", ".tmp", file.parentFile)
        try {
            action(temp)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun read(index: Int): List<ScriptLine>? {
        val key = version(active) ?: return null
        val chapter = File(folder, "$key/$index.gz")
        return try {
            DataInputStream(GZIPInputStream(chapter.inputStream().buffered())).use { stream ->
                val count = stream.readInt()
                if (count !in 0..1_000_000) return null
                List(count) { order ->
                    ScriptLine(order, stream.readInt(), stream.readUTF(), stream.readBoolean(),
                        stream.readUTF(), stream.readUTF(), stream.readUTF(), stream.readFloat())
                }
            }
        } catch (_: IOException) { null }
    }

    fun prepare(
        characters: List<CharacterProfile>,
        chapterCount: Int,
        paragraphs: (Int) -> List<String>,
        model: DirectorModel? = null,
        modelFile: File? = null,
        checkStop: () -> Unit = {},
        progress: (Int) -> Unit = {}
    ) {
        require(chapterCount > 0)
        val roster = characters.joinToString("\n") { "${it.rankOrder}:${it.id}:${it.gender}" }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("v1:$chapterCount:$roster".toByteArray()).joinToString("") { "%02x".format(it) }
        val key = "${model?.id ?: RULES}-$hash"
        val previous = version(active)
        if (previous == key && (0 until chapterCount).all { File(folder, "$key/$it.gz").isFile }) {
            progress(chapterCount)
            return
        }
        val dir = File(folder, key)
        check(dir.isDirectory || dir.mkdirs())
        val interrupted = version(pending)
        if (interrupted != null && interrupted != key && interrupted != previous) {
            File(folder, interrupted).deleteRecursively()
        }
        write(pending) { it.writeText(key) }
        val start = (0 until chapterCount).firstOrNull { !File(dir, "$it.gz").isFile } ?: chapterCount
        progress(start)
        checkStop()
        model?.let { LocalDirector(it, requireNotNull(modelFile), checkStop) }.use { director ->
            for (index in start until chapterCount) {
                checkStop()
                val base = FastCastScanner.parseChapterScript(paragraphs(index), characters, FastCastScanner.MAX_TOP_NAMED)
                val lines = if (director == null) base else
                    DialogueDirector.refine(base, characters, checkStop, director::choose)
                checkStop()
                write(File(dir, "$index.gz")) { tmp ->
                    DataOutputStream(GZIPOutputStream(tmp.outputStream().buffered())).use { out ->
                        out.writeInt(lines.size)
                        for (line in lines) {
                            out.writeInt(line.paragraphIndex)
                            out.writeUTF(line.text)
                            out.writeBoolean(line.isDialogue)
                            out.writeUTF(line.characterId)
                            out.writeUTF(line.characterName)
                            out.writeUTF(line.detectedLang)
                            out.writeFloat(line.confidence)
                        }
                    }
                }
                progress(index + 1)
            }
        }
        checkStop()
        write(active) { it.writeText(key) }
        pending.delete()
        if (previous != null && previous != key) File(folder, previous).deleteRecursively()
    }

    fun clear() { folder.deleteRecursively() }

    companion object {
        const val RULES = "rules"
    }
}
