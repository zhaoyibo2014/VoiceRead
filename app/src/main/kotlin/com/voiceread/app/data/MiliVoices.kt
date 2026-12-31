package com.voiceread.app.data

import android.content.Context
import com.voiceread.app.R
import com.voiceread.cast.FastCastScanner
import com.voiceread.tts.MiliVoice

internal val MiliVoice.labelRes: Int get() = when (this) {
    MiliVoice.LINXI -> R.string.mili_linxi
    MiliVoice.SUQING -> R.string.mili_suqing
    MiliVoice.LUCHUAN -> R.string.mili_luchuan
}

internal fun miliVoices(context: Context) = MiliVoice.entries.map { voice ->
    VoiceProfileEntity(
        id = voice.id, customName = context.getString(voice.labelRes),
        gender = if (voice == MiliVoice.LUCHUAN) "MALE" else "FEMALE",
        isNarratorPreferred = voice == MiliVoice.LINXI,
        f0MedianHz = 0f, isBuiltIn = true, sourceType = "BUILTIN",
        dirPath = "", cleanWavPath = "", rawWavPath = "", createdAt = 0L
    )
}

// Reserve Linxi for narration. Character choices made in another engine remain in Room.
internal fun BookCharacterEntity.miliVoice(keepManual: Boolean): MiliVoice {
    if (keepManual) MiliVoice.fromId(assignedVoiceId)?.let { return it }
    return when {
        characterId == FastCastScanner.ID_NARRATOR -> MiliVoice.LINXI
        gender == "MALE" || characterId == FastCastScanner.ID_OTHER_MALE -> MiliVoice.LUCHUAN
        gender == "FEMALE" || characterId == FastCastScanner.ID_OTHER_FEMALE -> MiliVoice.SUQING
        else -> MiliVoice.LINXI
    }
}
