package com.voiceread.app.data

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.voiceread.app.R
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.TtsPlaybackController
import com.voiceread.book.ChapterIndexEntry
import com.voiceread.book.EncodingDetector
import com.voiceread.book.EpubChapterLoader
import com.voiceread.book.TxtChapterIndexer
import com.voiceread.cast.AutoCastMatcher
import com.voiceread.cast.CastScanReport
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.UUID
import kotlin.math.abs

class VoiceReadRepository(
    private val context: Context,
    private val db: AppDatabase,
    private val models: ModelDownloadManager
) {
    val booksDir = File(context.filesDir, "books").apply { mkdirs() }
    val voicesDir = File(context.filesDir, "voices").apply { mkdirs() }

    val booksFlow = db.bookDao().observeAll().map { books -> books.map { it.localized() } }
    val voicesFlow = db.voiceProfileDao().observeAll()

    // Both the picker and the reader must use the same engine-specific voice pool.
    val castVoicesFlow = combine(
        voicesFlow, models.activeTtsEngineId,
        models.packs.map { packs -> packs.map { it.id to it.isDownloaded } }.distinctUntilChanged()
    ) { voices, _, _ -> playableVoices(voices) }.flowOn(Dispatchers.IO)

    private fun playableVoices(voices: List<VoiceProfileEntity>): List<VoiceProfileEntity> = when {
        models.resolveEffectiveTtsEngineId() == ModelDownloadManager.PACK_TTS_17B_HQ ->
            voices.filter { !it.isBuiltIn && it.sourceType != "BUILTIN" && File(it.cleanWavPath).isFile }
        models.isBertCustomVitsReady() -> TtsPlaybackController.builtInBertVoices(context)
        models.isCustomVitsReady() -> TtsPlaybackController.builtInBertVoices(context).take(1)
        else -> emptyList()
    }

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

            // Derive defaults when opening the book, even if no engine was installed at import.
            db.bookDao().insertCharacters(scanReport.characters.map { it.toEntity(bookId) })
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
        if (book.castTopX == 1) return@withContext baseScript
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

    suspend fun rescanCharacters(book: BookEntity): Int = withContext(Dispatchers.IO) {
        val file = File(book.filePath)
        check(file.isFile) { context.getString(R.string.book_unreadable) }
        val chapters = db.bookDao().getChapters(book.id)
        val report = if (book.format == "EPUB") {
            FastCastScanner.scanChapters(chapters.size) { i ->
                EpubChapterLoader.readChapterParagraphs(file, chapters[i].zipEntryPath).joinToString("\n")
            }
        } else {
            val index = chapters.map { ChapterIndexEntry(it.chapterIndex, it.title, it.byteStart, it.byteEnd) }
            FastCastScanner.scanTxtBook(file, index, Charset.forName(book.encodingName))
        }
        val count = report.characters.count { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }
        if (count > 0) db.withTransaction {
            val previous = db.bookDao().getCharacters(book.id)
            if (db.bookDao().getById(book.id) != null) {
                db.bookDao().insertCharacters(mergeRescan(book.id, previous, report.characters))
            }
        }
        count
    }

    suspend fun autoAssignCastVoices(bookId: String) = withContext(Dispatchers.IO) {
        val voices = playableVoices(db.voiceProfileDao().getAll()).map { it.toSlotInfo() }
        db.withTransaction {
            val book = db.bookDao().getById(bookId) ?: return@withTransaction
            val chars = db.bookDao().getCharacters(bookId).map { it.toDomain() }
            val autoMap = AutoCastMatcher.autoAssignVoices(chars, book.castTopX, voices)
            for ((charId, voiceId) in autoMap) db.bookDao().assignVoice(bookId, charId, voiceId)
        }
    }

    suspend fun updateBookTopX(bookId: String, topX: Int) {
        db.bookDao().updateCastTopX(bookId, topX.coerceIn(1, FastCastScanner.MAX_TOP_NAMED))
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
}
