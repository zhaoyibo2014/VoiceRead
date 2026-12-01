package com.voiceread.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface VoiceProfileDao {
    @Query("SELECT * FROM voice_profiles ORDER BY isBuiltIn ASC, createdAt DESC")
    fun observeAll(): Flow<List<VoiceProfileEntity>>

    @Query("SELECT * FROM voice_profiles ORDER BY isBuiltIn ASC, createdAt DESC")
    suspend fun getAll(): List<VoiceProfileEntity>

    @Query("SELECT * FROM voice_profiles WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): VoiceProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: VoiceProfileEntity)

    @Query("UPDATE voice_profiles SET customName = :name, gender = :gender, refText = :refText WHERE id = :id")
    suspend fun updateMeta(id: String, name: String, gender: String, refText: String)

    @Query("UPDATE voice_profiles SET spkEmbPath = :spkPath, refCodesPath = :codesPath WHERE id = :id")
    suspend fun updateLatents(id: String, spkPath: String, codesPath: String)

    @Query("DELETE FROM voice_profiles WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE id = :bookId LIMIT 1")
    fun observeById(bookId: String): Flow<BookEntity?>

    @Query("SELECT * FROM books WHERE id = :bookId LIMIT 1")
    suspend fun getById(bookId: String): BookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBook(book: BookEntity)

    @Query("UPDATE books SET lastChapterIndex = :chapterIdx, lastLineOrder = :lineOrder, updatedAt = :now WHERE id = :bookId")
    suspend fun updateProgress(bookId: String, chapterIdx: Int, lineOrder: Int, now: Long = System.currentTimeMillis())

    @Query("UPDATE books SET castTopX = :topX WHERE id = :bookId")
    suspend fun updateCastTopX(bookId: String, topX: Int)

    @Query("UPDATE books SET castAnalysisMode = :mode WHERE id = :bookId")
    suspend fun updateCastMode(bookId: String, mode: String)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBook(bookId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<BookChapterEntity>)

    @Query("SELECT * FROM book_chapters WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    suspend fun getChapters(bookId: String): List<BookChapterEntity>

    @Query("SELECT * FROM book_chapters WHERE bookId = :bookId AND chapterIndex = :idx LIMIT 1")
    suspend fun getChapter(bookId: String, idx: Int): BookChapterEntity?

    @Query("DELETE FROM book_chapters WHERE bookId = :bookId")
    suspend fun deleteChapters(bookId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCharacters(characters: List<BookCharacterEntity>)

    @Query("SELECT * FROM book_characters WHERE bookId = :bookId ORDER BY rankOrder ASC")
    fun observeCharacters(bookId: String): Flow<List<BookCharacterEntity>>

    @Query("SELECT * FROM book_characters WHERE bookId = :bookId ORDER BY rankOrder ASC")
    suspend fun getCharacters(bookId: String): List<BookCharacterEntity>

    @Query("UPDATE book_characters SET assignedVoiceId = :voiceId WHERE bookId = :bookId AND characterId = :charId")
    suspend fun assignVoice(bookId: String, charId: String, voiceId: String)

    @Query("UPDATE book_characters SET gender = :gender WHERE bookId = :bookId AND characterId = :charId")
    suspend fun updateCharacterGender(bookId: String, charId: String, gender: String)

    @Query("DELETE FROM book_characters WHERE bookId = :bookId")
    suspend fun deleteCharacters(bookId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLineOverride(override: LineSpeakerOverrideEntity)

    @Query("SELECT * FROM line_speaker_overrides WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun getLineOverrides(bookId: String, chapterIndex: Int): List<LineSpeakerOverrideEntity>
}
