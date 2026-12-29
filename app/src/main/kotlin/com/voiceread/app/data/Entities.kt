package com.voiceread.app.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "voice_profiles")
data class VoiceProfileEntity(
    @PrimaryKey val id: String,
    val customName: String,
    val gender: String, // MALE, FEMALE, NEUTRAL
    val f0MedianHz: Float,
    val isBuiltIn: Boolean = false,
    val isNarratorPreferred: Boolean = false,
    val sourceType: String, // MIC, INTERNAL, IMPORT, BUILTIN
    val dirPath: String,
    val cleanWavPath: String,
    val rawWavPath: String,
    val spkEmbPath: String = "",
    val refCodesPath: String = "",
    val refText: String = "",
    val durationSec: Float = 0f,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey val id: String,
    val title: String,
    val author: String,
    val synopsis: String,
    val filePath: String,
    val encodingName: String,
    val format: String, // TXT, EPUB
    val coverSeed: Int = 0,
    val totalChapters: Int = 0,
    val castTopX: Int = 3, // 默认 3: 旁白 + 第1主角 + 第2主角 + 其他男女兜底 (范围 1..30)
    val castAnalysisMode: String = "FAST_ZERO_MODEL", // FAST_ZERO_MODEL, rules, or a DirectorModel ID
    val lastChapterIndex: Int = 0,
    val lastLineOrder: Int = 0,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "book_chapters",
    primaryKeys = ["bookId", "chapterIndex"],
    indices = [Index(value = ["bookId"])]
)
data class BookChapterEntity(
    val bookId: String,
    val chapterIndex: Int,
    val title: String,
    val byteStart: Long,
    val byteEnd: Long,
    val zipEntryPath: String = ""
)

@Entity(
    tableName = "book_characters",
    primaryKeys = ["bookId", "characterId"],
    indices = [Index(value = ["bookId", "rankOrder"])]
)
data class BookCharacterEntity(
    val bookId: String,
    val characterId: String,
    val rankOrder: Int, // 0=旁白, 1..30=实名主角, 998=其他男, 999=其他女
    val canonicalName: String,
    val roleSummary: String,
    val gender: String, // MALE, FEMALE, NEUTRAL
    val dialogueCount: Int,
    val chaptersAppeared: Int,
    val sampleLine: String,
    val assignedVoiceId: String = "",
    val colorHex: Long = 0xFF4F46E5
)

@Entity(
    tableName = "line_speaker_overrides",
    primaryKeys = ["bookId", "chapterIndex", "lineOrder"]
)
data class LineSpeakerOverrideEntity(
    val bookId: String,
    val chapterIndex: Int,
    val lineOrder: Int,
    val characterId: String
)
