package com.voiceread.cast

/**
 * 智能角色 ↔ 本地声线库配对器：
 *  - 根据 Top-X (1..30) 拆分「旁白 + Top-(X-1) 实名主角 + 其他男/女兜底」；
 *  - 智能按男女声自动轮询匹配用户本地声线库（避免男角配女声，优先错开主角声线不撞音）；
 *  - 完整保留用户手工指定的映射。
 */
object AutoCastMatcher {
    fun autoAssignVoices(
        characters: List<CharacterProfile>,
        topX: Int,
        availableVoices: List<VoiceSlotInfo>,
        existingManualMap: Map<String, String> = emptyMap()
    ): Map<String, String> {
        if (availableVoices.isEmpty()) return existingManualMap

        val clampedX = topX.coerceIn(1, FastCastScanner.MAX_TOP_NAMED)
        val maleVoices = availableVoices.filter { it.gender == VoiceGender.MALE }.ifEmpty { availableVoices }
        val femaleVoices = availableVoices.filter { it.gender == VoiceGender.FEMALE }.ifEmpty { availableVoices }
        val narratorVoice = availableVoices.firstOrNull { it.isNarratorPreferred }
            ?: availableVoices.firstOrNull { it.gender == VoiceGender.NEUTRAL }
            ?: maleVoices.first()

        val result = HashMap<String, String>(existingManualMap)

        // 1. 旁白
        result.putIfAbsent(FastCastScanner.ID_NARRATOR, narratorVoice.voiceId)

        // 2. 其他男/女兜底
        result.putIfAbsent(FastCastScanner.ID_OTHER_MALE, maleVoices.last().voiceId)
        result.putIfAbsent(FastCastScanner.ID_OTHER_FEMALE, femaleVoices.last().voiceId)

        // 3. Top-(X-1) 实名角色按同性别轮询分配（尽量错开）
        val activeNamed = characters
            .filter { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }
            .sortedBy { it.rankOrder }
            .take((clampedX - 1).coerceAtLeast(0))

        // 若同性别声线池有 2 条以上，实名主角优先错开旁白已占用的声线
        var maleIdx = if (maleVoices.size > 1 && maleVoices[0].voiceId == narratorVoice.voiceId) 1 else 0
        var femaleIdx = if (femaleVoices.size > 1 && femaleVoices[0].voiceId == narratorVoice.voiceId) 1 else 0
        for (cp in activeNamed) {
            if (cp.id in result) continue
            val chosen = when (cp.gender) {
                VoiceGender.FEMALE -> femaleVoices[femaleIdx++ % femaleVoices.size]
                VoiceGender.MALE -> maleVoices[maleIdx++ % maleVoices.size]
                VoiceGender.NEUTRAL -> narratorVoice
            }
            result[cp.id] = chosen.voiceId
        }
        return result
    }
}
