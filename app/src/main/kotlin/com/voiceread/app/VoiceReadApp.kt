package com.voiceread.app

import android.app.Application
import com.voiceread.app.data.AppDatabase
import com.voiceread.app.data.VoiceReadRepository
import com.voiceread.app.service.ChapterAudioCacheManager
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.TtsPlaybackController
import com.voiceread.book.L10n

class VoiceReadApp : Application() {
    lateinit var database: AppDatabase
        private set
    lateinit var repository: VoiceReadRepository
        private set
    lateinit var modelManager: ModelDownloadManager
        private set
    lateinit var audioCache: ChapterAudioCacheManager
        private set
    lateinit var playbackController: TtsPlaybackController
        private set

    override fun onCreate() {
        super.onCreate()
        L10n.resources = { getString(it.stringRes) }
        database = AppDatabase.get(this)
        modelManager = ModelDownloadManager(this)
        repository = VoiceReadRepository(this, database, modelManager)
        audioCache = ChapterAudioCacheManager(this)
        playbackController = TtsPlaybackController(
            context = this,
            modelManager = modelManager,
            audioCache = audioCache,
            onLatentsExtracted = { vid, spk, codes -> repository.updateVoiceLatents(vid, spk, codes) },
            onProgressUpdated = { bid, ch, line -> repository.updateProgress(bid, ch, line) }
        )
    }
}
