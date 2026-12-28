package com.voiceread.app.data

import android.content.Context
import android.net.Uri
import com.voiceread.app.R
import com.voiceread.book.ChapterIndexEntry
import com.voiceread.book.EncodingDetector
import com.voiceread.book.EpubChapterLoader
import com.voiceread.book.TxtChapterIndexer
import com.voiceread.cast.AutoCastMatcher
import com.voiceread.cast.CastScanReport
import com.voiceread.cast.CharacterProfile
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import com.voiceread.cast.VoiceGender
import com.voiceread.cast.VoiceSlotInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.UUID
import kotlin.math.abs

class VoiceReadRepository(
    private val context: Context,
    private val db: AppDatabase
) {
    val booksDir = File(context.filesDir, "books").apply { mkdirs() }
    val voicesDir = File(context.filesDir, "voices").apply { mkdirs() }

    val booksFlow = db.bookDao().observeAll().map { books -> books.map { it.localized() } }
    val voicesFlow = db.voiceProfileDao().observeAll()

    fun observeBook(bookId: String) = db.bookDao().observeById(bookId).map { it?.localized() }
    fun observeCharacters(bookId: String) = db.bookDao().observeCharacters(bookId)
        .map { characters -> characters.map { it.localized() } }

    suspend fun importBookFromUri(uri: Uri, displayName: String): BookEntity = withContext(Dispatchers.IO) {
        val ext = displayName.substringAfterLast('.', "txt").lowercase()
        val bookId = "book_${UUID.randomUUID().toString().take(8)}"
        val dst = File(booksDir, "$bookId.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dst).use { output -> input.copyTo(output) }
        } ?: error(context.getString(R.string.book_unreadable))
        importBookFromLocalFile(dst, displayName.substringBeforeLast('.'))
    }

    suspend fun importBookFromLocalFile(file: File, fallbackTitle: String = file.nameWithoutExtension): BookEntity =
        withContext(Dispatchers.IO) {
            val bookId = "book_${UUID.randomUUID().toString().take(8)}"
            val ext = file.extension.lowercase().ifEmpty { "txt" }
            val storedFile = if (file.parentFile == booksDir) file else {
                File(booksDir, "$bookId.$ext").also { file.copyTo(it, overwrite = true) }
            }

            val bookEntity: BookEntity
            val chapterEntities: List<BookChapterEntity>
            val scanReport: CastScanReport

            if (ext == "epub") {
                val indexed = EpubChapterLoader.index(storedFile, fallbackTitle)
                bookEntity = BookEntity(
                    id = bookId,
                    title = indexed.title,
                    author = indexed.author,
                    synopsis = indexed.synopsis,
                    filePath = storedFile.absolutePath,
                    encodingName = "UTF-8",
                    format = "EPUB",
                    coverSeed = abs(indexed.title.hashCode()),
                    totalChapters = indexed.chapters.size
                )
                chapterEntities = indexed.chapters.map {
                    BookChapterEntity(bookId, it.index, it.sourceTitle.orEmpty(), 0L, 0L, it.zipEntryPath)
                }
                scanReport = FastCastScanner.scanChapters(indexed.chapters.size) { idx ->
                    EpubChapterLoader.readChapterParagraphs(storedFile, indexed.chapters[idx].zipEntryPath).joinToString("\n")
                }
            } else {
                val charset = EncodingDetector.detect(storedFile)
                val indexed = TxtChapterIndexer.index(storedFile, fallbackTitle)
                bookEntity = BookEntity(
                    id = bookId,
                    title = indexed.title,
                    author = indexed.author,
                    synopsis = indexed.synopsis,
                    filePath = storedFile.absolutePath,
                    encodingName = indexed.encodingName,
                    format = "TXT",
                    coverSeed = abs(indexed.title.hashCode()),
                    totalChapters = indexed.chapters.size
                )
                chapterEntities = indexed.chapters.map {
                    BookChapterEntity(bookId, it.index, it.title, it.byteStart, it.byteEnd, "")
                }
                scanReport = FastCastScanner.scanTxtBook(storedFile, indexed.chapters, charset)
            }

            db.bookDao().upsertBook(bookEntity)
            db.bookDao().insertChapters(chapterEntities)

            val allVoices = buildCastCandidateVoices()
            val autoMap = AutoCastMatcher.autoAssignVoices(scanReport.characters, bookEntity.castTopX, allVoices)
            val charEntities = scanReport.characters.map { cp ->
                BookCharacterEntity(
                    bookId = bookId,
                    characterId = cp.id,
                    rankOrder = cp.rankOrder,
                    canonicalName = cp.canonicalName,
                    roleSummary = cp.roleSummary,
                    gender = cp.gender.name,
                    dialogueCount = cp.dialogueCount,
                    chaptersAppeared = cp.chaptersAppeared,
                    sampleLine = cp.sampleLine,
                    assignedVoiceId = autoMap[cp.id].orEmpty(),
                    colorHex = cp.colorHex
                )
            }
            db.bookDao().insertCharacters(charEntities)
            bookEntity
        }

    suspend fun getChapters(bookId: String): List<BookChapterEntity> = withContext(Dispatchers.IO) {
        db.bookDao().getChapters(bookId).map { it.localized() }
    }

    suspend fun loadChapterScript(book: BookEntity, chapterIndex: Int): List<ScriptLine> = withContext(Dispatchers.IO) {
        val ch = db.bookDao().getChapter(book.id, chapterIndex) ?: return@withContext emptyList()
        val file = File(book.filePath)
        if (!file.isFile) return@withContext emptyList()

        val paragraphs = if (book.format == "EPUB") {
            EpubChapterLoader.readChapterParagraphs(file, ch.zipEntryPath)
        } else {
            val charset = runCatching { Charset.forName(book.encodingName) }.getOrDefault(Charsets.UTF_8)
            TxtChapterIndexer.readChapterParagraphs(
                file,
                ChapterIndexEntry(ch.chapterIndex, ch.title, ch.byteStart, ch.byteEnd),
                charset
            )
        }

        val chars = db.bookDao().getCharacters(book.id).map { it.localized().toDomain() }
        val baseScript = FastCastScanner.parseChapterScript(paragraphs, chars, book.castTopX)
        val overrides = db.bookDao().getLineOverrides(book.id, chapterIndex).associateBy { it.lineOrder }
        val charById = chars.associateBy { it.id }
        baseScript.map { line ->
            val ov = overrides[line.lineOrder]
            if (ov != null) {
                val targetChar = charById[ov.characterId]
                line.copy(
                    characterId = ov.characterId,
                    characterName = targetChar?.canonicalName ?: line.characterName
                )
            } else line
        }
    }

    suspend fun autoAssignCastVoices(bookId: String, topX: Int) = withContext(Dispatchers.IO) {
        val chars = db.bookDao().getCharacters(bookId).map { it.toDomain() }
        val voices = buildCastCandidateVoices()
        val autoMap = AutoCastMatcher.autoAssignVoices(chars, topX, voices)
        for ((charId, voiceId) in autoMap) {
            db.bookDao().assignVoice(bookId, charId, voiceId)
        }
    }

    /**
     * 剧本拆声候选声线池：始终包含预置双女声离线精调原声（清润女声 sid=0 / 温婉女声 sid=1）
     * 以及用户本地录制与本地导入的全部自定义声线。
     */
    private suspend fun buildCastCandidateVoices(): List<VoiceSlotInfo> {
        val builtIns = com.voiceread.app.service.TtsPlaybackController.builtInBertVoices(context).map { it.toSlotInfo() }
        val builtInIds = builtIns.map { it.voiceId }.toSet()
        val userVoices = db.voiceProfileDao().getAll()
            .filter { it.id !in builtInIds }
            .map { it.toSlotInfo() }
        return builtIns + userVoices
    }

    suspend fun updateBookTopX(bookId: String, topX: Int) = withContext(Dispatchers.IO) {
        db.bookDao().updateCastTopX(bookId, topX.coerceIn(1, 30))
        autoAssignCastVoices(bookId, topX.coerceIn(1, 30))
    }

    suspend fun updateCastMode(bookId: String, mode: String) = withContext(Dispatchers.IO) {
        db.bookDao().updateCastMode(bookId, mode)
    }

    suspend fun assignVoiceToCharacter(bookId: String, characterId: String, voiceId: String) = withContext(Dispatchers.IO) {
        db.bookDao().assignVoice(bookId, characterId, voiceId)
    }

    suspend fun toggleCharacterGender(bookId: String, characterId: String, currentGender: String) = withContext(Dispatchers.IO) {
        val next = when (currentGender) {
            "MALE" -> "FEMALE"
            "FEMALE" -> "MALE"
            else -> "FEMALE"
        }
        db.bookDao().updateCharacterGender(bookId, characterId, next)
    }

    suspend fun overrideLineSpeaker(bookId: String, chapterIndex: Int, lineOrder: Int, characterId: String) =
        withContext(Dispatchers.IO) {
            db.bookDao().upsertLineOverride(LineSpeakerOverrideEntity(bookId, chapterIndex, lineOrder, characterId))
        }

    suspend fun updateProgress(bookId: String, chapterIdx: Int, lineOrder: Int) = withContext(Dispatchers.IO) {
        db.bookDao().updateProgress(bookId, chapterIdx, lineOrder)
    }

    suspend fun saveVoiceProfile(profile: VoiceProfileEntity) = withContext(Dispatchers.IO) {
        db.voiceProfileDao().upsert(profile)
    }

    suspend fun updateVoiceMeta(id: String, name: String, gender: String, refText: String) = withContext(Dispatchers.IO) {
        db.voiceProfileDao().updateMeta(id, name, gender, refText)
    }

    suspend fun updateVoiceLatents(id: String, spkPath: String, codesPath: String) = withContext(Dispatchers.IO) {
        db.voiceProfileDao().updateLatents(id, spkPath, codesPath)
    }

    suspend fun deleteVoiceProfile(profile: VoiceProfileEntity) = withContext(Dispatchers.IO) {
        db.voiceProfileDao().deleteById(profile.id)
        File(profile.dirPath).deleteRecursively()
    }

    suspend fun deleteBook(book: BookEntity) = withContext(Dispatchers.IO) {
        db.bookDao().deleteChapters(book.id)
        db.bookDao().deleteCharacters(book.id)
        db.bookDao().deleteBook(book.id)
        File(book.filePath).delete()
    }

    private fun VoiceProfileEntity.toSlotInfo(): VoiceSlotInfo = VoiceSlotInfo(
        voiceId = id,
        customName = customName,
        gender = runCatching { VoiceGender.valueOf(gender) }.getOrDefault(VoiceGender.NEUTRAL),
        isNarratorPreferred = isNarratorPreferred
    )

    private fun BookCharacterEntity.toDomain(): CharacterProfile = CharacterProfile(
        id = characterId,
        rankOrder = rankOrder,
        canonicalName = canonicalName,
        roleSummary = roleSummary,
        gender = runCatching { VoiceGender.valueOf(gender) }.getOrDefault(VoiceGender.NEUTRAL),
        dialogueCount = dialogueCount,
        chaptersAppeared = chaptersAppeared,
        sampleLine = sampleLine,
        colorHex = colorHex
    )
}
