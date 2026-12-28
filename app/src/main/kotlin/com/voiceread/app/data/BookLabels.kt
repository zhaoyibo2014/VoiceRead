package com.voiceread.app.data

import com.voiceread.book.CoreText
import com.voiceread.cast.FastCastScanner

// Earlier imports stored generated labels in Chinese or English. Translate those on read
// without rewriting the database or translating names, excerpts or user-supplied voices.
internal fun BookEntity.localized(): BookEntity =
    if (CoreText.UNKNOWN_AUTHOR.matches(author)) copy(author = CoreText.UNKNOWN_AUTHOR.text()) else this

internal fun BookChapterEntity.localized(): BookChapterEntity {
    val number = chapterIndex + 1
    return when {
        // EPUB headings like "Chapter 1" may be the actual title. New imports leave
        // missing titles empty, so only fill them in when we know they are absent.
        title.isEmpty() -> copy(title = CoreText.CHAPTER.text(number))
        zipEntryPath.isEmpty() && CoreText.SECTION.matches(title, number) ->
            copy(title = CoreText.SECTION.text(number))
        else -> this
    }
}

private val generatedSummaries = listOf(
    CoreText.MOST_DIALOGUE, CoreText.SPEAKING_ROLE, CoreText.MAIN_LEAD, CoreText.MAIN_ROLE,
    CoreText.NARRATOR_DESCRIPTION, CoreText.OTHER_MALE_DESCRIPTION, CoreText.OTHER_FEMALE_DESCRIPTION,
    CoreText.EXTRA_MALE_DESCRIPTION, CoreText.EXTRA_FEMALE_DESCRIPTION
)

internal fun BookCharacterEntity.localized(): BookCharacterEntity {
    val (name, example) = when (characterId) {
        FastCastScanner.ID_NARRATOR -> CoreText.NARRATOR.text() to CoreText.SAMPLE_NARRATOR
        FastCastScanner.ID_OTHER_MALE -> CoreText.OTHER_MALE.text() to CoreText.SAMPLE_MAN
        FastCastScanner.ID_OTHER_FEMALE -> CoreText.OTHER_FEMALE.text() to CoreText.SAMPLE_WOMAN
        else -> canonicalName to CoreText.SAMPLE_CHARACTER
    }
    val summary = if (CoreText.SPEAKING_CHAPTERS.matches(roleSummary, chaptersAppeared)) {
        CoreText.SPEAKING_CHAPTERS.text(chaptersAppeared)
    } else {
        generatedSummaries.firstOrNull { it.matches(roleSummary) }?.text() ?: roleSummary
    }
    return copy(
        canonicalName = name,
        roleSummary = summary,
        sampleLine = if (example.matches(sampleLine)) example.text() else sampleLine
    )
}
