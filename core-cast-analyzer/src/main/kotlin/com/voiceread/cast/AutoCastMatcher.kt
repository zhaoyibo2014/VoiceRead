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
        if (availableVoices.isEmpty()) return emptyMap()

        val clampedX = topX.coerceIn(1, FastCastScanner.MAX_TOP_NAMED)
        val narrator = FastCastScanner.ID_NARRATOR
        val availableIds = availableVoices.map { it.voiceId }.toSet()
        val result = existingManualMap.filterValues { it in availableIds }.toMutableMap()
        val activeNamed = characters
            .filter { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }
            .sortedBy { it.rankOrder }
            .take(clampedX - 1)

        // Reserve manual choices first. Share usage counts across gender pools:
        // a model with only female voices also serves male and unknown characters.
        val usage = activeNamed.mapNotNull { result[it.id] }.groupingBy { it }.eachCount().toMutableMap()
        val narratorId = result.getOrPut(narrator) {
            availableVoices.minWith(compareBy(
                { usage[it.voiceId] ?: 0 }, { !it.isNarratorPreferred }, { it.gender != VoiceGender.NEUTRAL }
            )).voiceId
        }
        usage[narratorId] = usage.getOrDefault(narratorId, 0) + 1
        var previous = narratorId

        fun choose(gender: VoiceGender): String {
            val pool = if (gender == VoiceGender.NEUTRAL) availableVoices else
                availableVoices.filter { it.gender == gender }.ifEmpty { availableVoices }
            return pool.minWith(compareBy(
                { usage[it.voiceId] ?: 0 }, { it.voiceId == previous }, { it.voiceId == narratorId }
            )).voiceId
        }

        fun assign(id: String, gender: VoiceGender) {
            previous = result.getOrPut(id) {
                choose(gender).also { usage[it] = usage.getOrDefault(it, 0) + 1 }
            }
        }
        for (cp in activeNamed) assign(cp.id, cp.gender)
        assign(FastCastScanner.ID_OTHER_MALE, VoiceGender.MALE)
        assign(FastCastScanner.ID_OTHER_FEMALE, VoiceGender.FEMALE)
        return result
    }
}
