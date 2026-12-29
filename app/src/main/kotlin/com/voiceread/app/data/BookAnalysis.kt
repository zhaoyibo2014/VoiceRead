package com.voiceread.app.data

import com.voiceread.cast.BookScriptStore
import com.voiceread.cast.DirectorModel
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import com.voiceread.cast.VoiceGender
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AnalysisState(
    val bookId: String = "", val mode: String = "", val done: Int = 0,
    val running: Boolean = false, val failed: Boolean = false
)

/** One session for the app. Leaving the cast screen does not start a second model. */
class BookAnalysis(private val repository: VoiceReadRepository) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = MutableStateFlow(AnalysisState())
    val state = current.asStateFlow()
    @Volatile private var job: Job? = null

    @Synchronized
    fun start(book: BookEntity, model: DirectorModel?) {
        if (job?.isCompleted == false) return
        val initial = AnalysisState(book.id, model?.id ?: BookScriptStore.RULES, running = true)
        current.value = initial
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                repository.prepareBook(book, model) { progress -> current.value = initial.copy(done = progress) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                current.value = current.value.copy(failed = true)
            }
        }.also { task ->
            task.invokeOnCompletion { current.value = current.value.copy(running = false) }
            task.start()
        }
    }

    fun pause() { job?.cancel() }

    suspend fun pauseForPlayback() {
        job?.cancelAndJoin()
    }

    suspend fun stopForBook(id: String) {
        val active = synchronized(this) { job.takeIf { current.value.bookId == id } }
        active?.cancelAndJoin()
    }
}

// Bind the saved character IDs at playback time. Changing voices, UI language or
// the number of lead roles never invokes the director or rewrites book text.
internal fun List<ScriptLine>.applyCast(characters: List<BookCharacterEntity>, topX: Int): List<ScriptLine> {
    val lookup = characters.associateBy { it.characterId }
    val narrator = lookup[FastCastScanner.ID_NARRATOR] ?: return this
    return map { line ->
        val actor = lookup[line.characterId]
        val target = when {
            topX <= 1 || actor == null -> narrator
            actor.rankOrder == 0 || actor.rankOrder >= 998 || actor.rankOrder < topX -> actor
            actor.gender == VoiceGender.FEMALE.name -> lookup[FastCastScanner.ID_OTHER_FEMALE] ?: narrator
            actor.gender == VoiceGender.MALE.name -> lookup[FastCastScanner.ID_OTHER_MALE] ?: narrator
            else -> narrator
        }
        line.copy(characterId = target.characterId, characterName = target.canonicalName,
            isDialogue = topX > 1 && line.isDialogue)
    }
}
