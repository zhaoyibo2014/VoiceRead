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
import com.voiceread.cast.BookScriptStore
import com.voiceread.cast.DirectorModel
import kotlinx.coroutines.ensureActive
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
    val analysis = BookAnalysis(this)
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
        models.resolveEffectiveTtsEngineId() == ModelDownloadManager.PACK_TTS_MILI -> miliVoices(context)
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

    private fun scripts(book: BookEntity) = BookScriptStore(File(context.filesDir, "scripts/${book.id}"))

    suspend fun pendingAnalysis(book: BookEntity): AnalysisState? = withContext(Dispatchers.IO) {
        val store = scripts(book)
        store.pendingMode?.let { mode -> AnalysisState(book.id, mode, store.savedProgress(mode)) }
    }

    private fun readParagraphs(book: BookEntity, ch: BookChapterEntity): List<String> {
        val file = File(book.filePath)
        return if (book.format == "EPUB") {
            EpubChapterLoader.readChapterParagraphs(file, ch.zipEntryPath)
        } else {
            val charset = runCatching { Charset.forName(book.encodingName) }.getOrDefault(Charsets.UTF_8)
            TxtChapterIndexer.readChapterParagraphs(
                file,
                ChapterIndexEntry(ch.chapterIndex, ch.title, ch.byteStart, ch.byteEnd),
                charset
            )
        }
    }

    suspend fun prepareBook(book: BookEntity, model: DirectorModel?, progress: (Int) -> Unit) =
        withContext(Dispatchers.IO) {
            val characters = db.bookDao().getCharacters(book.id).map { it.toDomain() }
            val chapters = db.bookDao().getChapters(book.id)
            check(File(book.filePath).isFile && chapters.size == book.totalChapters)
            if (model != null) check(characters.any { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED })
            scripts(book).prepare(
                characters, chapters.size, { readParagraphs(book, chapters[it]) },
                model, model?.let(models::directorLlmFile), { ensureActive() }, progress
            )
            db.bookDao().updateCastMode(book.id, model?.id ?: BookScriptStore.RULES)
        }

    suspend fun loadChapterScript(book: BookEntity, chapterIndex: Int): List<ScriptLine> = withContext(Dispatchers.IO) {
        val rows = db.bookDao().getCharacters(book.id).map { it.localized() }
        val chars = rows.map { it.toDomain() }
        val prepared = scripts(book).read(chapterIndex)
        val baseScript = if (prepared != null) prepared.applyCast(rows, book.castTopX) else {
            // Backwards compatibility for books without a prepared script.
            val ch = db.bookDao().getChapter(book.id, chapterIndex) ?: return@withContext emptyList()
            if (!File(book.filePath).isFile) return@withContext emptyList()
            FastCastScanner.parseChapterScript(readParagraphs(book, ch), chars, book.castTopX)
        }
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
        analysis.stopForBook(book.id)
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
                val merged = mergeRescan(book.id, previous, report.characters)
                db.bookDao().insertCharacters(merged)
                // Stable IDs keep the last script usable until a new pass completes.
                fun roster(rows: List<BookCharacterEntity>) = rows.filter {
                    it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED
                }.associate { it.characterId to it.rankOrder }
                if (roster(previous) != roster(merged)) {
                    db.bookDao().updateCastMode(book.id, "FAST_ZERO_MODEL")
                }
            }
        }
        count
    }

    suspend fun autoAssignCastVoices(bookId: String) = withContext(Dispatchers.IO) {
        val voices = playableVoices(db.voiceProfileDao().getAll()).map { it.toSlotInfo() }
        db.withTransaction {
            val book = db.bookDao().getById(bookId) ?: return@withTransaction
            val rows = db.bookDao().getCharacters(bookId)
            val autoMap = if (models.resolveEffectiveTtsEngineId() == ModelDownloadManager.PACK_TTS_MILI) {
                rows.associate { it.characterId to it.miliVoice(keepManual = false).id }
            } else AutoCastMatcher.autoAssignVoices(rows.map { it.toDomain() }, book.castTopX, voices)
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

    /** Publish a whole selection or none. Only newly created directories may be rolled back. */
    suspend fun saveVideoVoices(drafts: List<VoiceProfileEntity>) = withContext(Dispatchers.IO) {
        val created = mutableListOf<File>()
        try {
            val profiles = drafts.map { draft ->
                require(draft.id.matches(Regex("v_[a-f0-9-]{36}")))
                val dest = File(voicesDir, draft.id)
                check(dest.mkdir())
                created.add(dest)
                val clean = File(draft.cleanWavPath).copyTo(File(dest, "ref_clean_24k.wav"))
                val raw = File(draft.rawWavPath).copyTo(File(dest, "preview_raw_24k.wav"))
                draft.copy(dirPath = dest.path, cleanWavPath = clean.path, rawWavPath = raw.path)
            }
            db.withTransaction {
                for (profile in profiles) db.voiceProfileDao().upsert(profile)
            }
        } catch (failure: Throwable) {
            created.forEach { it.deleteRecursively() }
            throw failure
        }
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
        analysis.stopForBook(book.id)
        scripts(book).clear()
        db.bookDao().deleteChapters(book.id)
        db.bookDao().deleteCharacters(book.id)
        db.bookDao().deleteBook(book.id)
        File(book.filePath).delete()
    }
}
