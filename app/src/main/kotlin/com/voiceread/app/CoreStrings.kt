package com.voiceread.app

import androidx.annotation.StringRes
import com.voiceread.book.CoreText

/** Bridge for shared JVM code. The Android compiler checks each resource reference. */
@get:StringRes
internal val CoreText.stringRes: Int
    get() = when (this) {
        CoreText.CHAPTER -> R.string.chapter
        CoreText.FEMALE -> R.string.female
        CoreText.MALE -> R.string.male
        CoreText.MEDIA_NO_AUDIO -> R.string.media_no_audio
        CoreText.NEUTRAL -> R.string.neutral
        CoreText.MISSING_PATHS -> R.string.missing_paths
        CoreText.WAV_SHORT -> R.string.wav_short
        CoreText.WAV_MISSING_DATA -> R.string.wav_missing_data
        CoreText.UNKNOWN_AUTHOR -> R.string.unknown_author
        CoreText.SECTION -> R.string.section
        CoreText.CAST_MODE_FAST -> R.string.cast_mode_fast
        CoreText.CAST_MODE_DIRECTOR -> R.string.cast_mode_director
        CoreText.NARRATOR -> R.string.narrator
        CoreText.NARRATOR_DESCRIPTION -> R.string.narrator_description
        CoreText.MOST_DIALOGUE -> R.string.most_dialogue
        CoreText.SPEAKING_CHAPTERS -> R.string.speaking_chapters
        CoreText.SPEAKING_ROLE -> R.string.speaking_role
        CoreText.OTHER_MALE -> R.string.other_male
        CoreText.OTHER_MALE_DESCRIPTION -> R.string.other_male_description
        CoreText.OTHER_FEMALE -> R.string.other_female
        CoreText.OTHER_FEMALE_DESCRIPTION -> R.string.other_female_description
        CoreText.FEMALE_WITH_NAME -> R.string.female_with_name
        CoreText.MALE_WITH_NAME -> R.string.male_with_name
        CoreText.MAIN_LEAD -> R.string.main_lead
        CoreText.MAIN_ROLE -> R.string.main_role
        CoreText.EXTRA_MALE_DESCRIPTION -> R.string.extra_male_description
        CoreText.EXTRA_FEMALE_DESCRIPTION -> R.string.extra_female_description
        CoreText.DSP_WARM -> R.string.dsp_warm
        CoreText.DSP_WARM_DETAILS -> R.string.dsp_warm_details
        CoreText.DSP_BRIGHT -> R.string.dsp_bright
        CoreText.DSP_BRIGHT_DETAILS -> R.string.dsp_bright_details
        CoreText.DSP_RAW -> R.string.dsp_raw
        CoreText.DSP_RAW_DETAILS -> R.string.dsp_raw_details
        CoreText.VITS_MISSING -> R.string.vits_missing
        CoreText.VITS_INIT_FAILED -> R.string.vits_init_failed
        CoreText.VITS_SYNTHESIS_FAILED -> R.string.vits_synthesis_failed
        CoreText.BERT_MISSING -> R.string.bert_missing
        CoreText.BERT_INIT_FAILED -> R.string.bert_init_failed
        CoreText.BERT_SYNTHESIS_FAILED -> R.string.bert_synthesis_failed
        CoreText.FAST_MISSING -> R.string.fast_missing
        CoreText.BASE_VOICE_FAILED -> R.string.base_voice_failed
        CoreText.FAST_INIT_FAILED -> R.string.fast_init_failed
        CoreText.REFERENCE_SHORT -> R.string.reference_short
        CoreText.VOICEPRINT_FAILED -> R.string.voiceprint_failed
        CoreText.FAST_SYNTHESIS_FAILED -> R.string.fast_synthesis_failed
        CoreText.SAMPLE_NARRATOR -> R.string.sample_narrator
        CoreText.SAMPLE_CHARACTER -> R.string.sample_character
        CoreText.SAMPLE_MAN -> R.string.sample_man
        CoreText.SAMPLE_WOMAN -> R.string.sample_woman
    }
