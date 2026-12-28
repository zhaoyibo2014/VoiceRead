package com.voiceread.cast


import com.voiceread.book.tr
enum class VoiceGender(val displayLabel: String, val symbol: String) {
    MALE(tr("男声", "Male"), "♂"),
    FEMALE(tr("女声", "Female"), "♀"),
    NEUTRAL(tr("中性", "Neutral"), "◎")
}

enum class CastAnalysisMode(val displayName: String) {
    FAST_ZERO_MODEL(tr("极速零模型", "Fast rule-based")),
    LOCAL_AI_DIRECTOR(tr("本地 AI 导演", "Local AI director"))
}

/**
 * 书籍中扫描出的演职员条目（rankOrder: 0=旁白, 1..30=实名主要人物, 998=其他男声, 999=其他女声）。
 */
data class CharacterProfile(
    val id: String,
    val rankOrder: Int,
    val canonicalName: String,
    val roleSummary: String,
    val gender: VoiceGender,
    val dialogueCount: Int,
    val chaptersAppeared: Int,
    val sampleLine: String,
    val aliases: List<String> = emptyList(),
    val colorHex: Long = 0xFF6366F1
)

/**
 * 章节内拆解后的单句剧本条目（供纯 Compose 伴读/剧场态渲染与多角色 TTS 演播）。
 */
data class ScriptLine(
    val lineOrder: Int,
    val paragraphIndex: Int,
    val text: String,
    val isDialogue: Boolean,
    val characterId: String,
    val characterName: String,
    val detectedLang: String,
    val confidence: Float = 1.0f
)

data class CastScanReport(
    val mode: CastAnalysisMode,
    val totalChaptersScanned: Int,
    val elapsedMs: Long,
    val characters: List<CharacterProfile> // 包含 旁白 + Top-30 实名角色 + 其他男/女兜底
)

data class VoiceSlotInfo(
    val voiceId: String,
    val customName: String,
    val gender: VoiceGender,
    val isNarratorPreferred: Boolean = false
)
