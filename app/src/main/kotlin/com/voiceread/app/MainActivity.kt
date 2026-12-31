package com.voiceread.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.MediaPlayer
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.os.ResultReceiver
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import com.voiceread.app.ui.screens.VideoImportDialog
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.voiceread.app.data.BookChapterEntity
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.BookEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.data.withPlayableVoices
import com.voiceread.app.data.miliVoices
import com.voiceread.app.service.FloatingRecorderService
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.TtsPlaybackController
import com.voiceread.app.service.VoiceRecorderService
import com.voiceread.app.ui.screens.BookshelfScreen
import com.voiceread.app.ui.screens.CastMappingScreen
import com.voiceread.app.ui.screens.ModelHubScreen
import com.voiceread.app.ui.screens.ModelGroup
import com.voiceread.app.data.AnalysisState
import com.voiceread.app.service.ModelPackCategory
import com.voiceread.app.ui.screens.PendingPurifiedDraft
import com.voiceread.app.ui.screens.ReaderScreen
import com.voiceread.app.ui.screens.VoiceStudioScreen
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.app.ui.theme.ReaderThemeMode
import com.voiceread.app.ui.theme.VoiceReadTheme
import com.voiceread.cast.ScriptLine
import com.voiceread.purify.PurifySubprocessService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.NumberFormat
import java.util.UUID

private enum class MainTab(@StringRes val labelRes: Int, val icon: ImageVector) {
    BOOKSHELF(R.string.tab_library, Icons.Rounded.AutoStories),
    STUDIO(R.string.tab_voices, Icons.Rounded.GraphicEq),
    MODELS(R.string.tab_models, Icons.Rounded.Memory)
}

private sealed interface SubRoute {
    data object None : SubRoute
    data class Reader(val bookId: String, val playCast: Boolean = false) : SubRoute
    data class CastMapping(val bookId: String, val returnToReader: Boolean) : SubRoute
}

private enum class PendingPermissionTarget { INTERNAL_RECORD, MIC_RECORD, FLOATING_BALL }

private data class PendingCharacterBind(
    val bookId: String,
    val characterId: String,
    val characterName: String,
    val returnToReader: Boolean
)

class MainActivity : ComponentActivity() {

    private val appInstance: VoiceReadApp get() = application as VoiceReadApp

    private val videoImport: VideoImport by viewModels()
    private val activeTabState = MutableStateFlow(MainTab.BOOKSHELF)
    private val subRouteState = MutableStateFlow<SubRoute>(SubRoute.None)
    private val themeModeState = MutableStateFlow(ReaderThemeMode.MORNING_PAPER)

    private val isImportingBookState = MutableStateFlow(false)
    private val importBookStatusState = MutableStateFlow("")
    private val isPurifyingState = MutableStateFlow(false)
    private val pendingDraftState = MutableStateFlow<PendingPurifiedDraft?>(null)
    private val playingPreviewPathState = MutableStateFlow<String?>(null)
    private val pendingBindState = MutableStateFlow<PendingCharacterBind?>(null)
    private val toastMessageState = MutableStateFlow<String?>(null)

    private var pendingPermTarget: PendingPermissionTarget? = null
    private var returnToPrevAppAfterProjection: Boolean = false
    private var previewPlayer: MediaPlayer? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val target = pendingPermTarget
        pendingPermTarget = null
        if (!micGranted) {
            if (videoImport.pendingLink != null) videoImport.error = R.string.microphone_permission
            videoImport.pendingLink = null
            emitMessage(getString(R.string.microphone_permission))
            return@registerForActivityResult
        }
        when (target) {
            PendingPermissionTarget.INTERNAL_RECORD -> requestMediaProjectionConsent()
            PendingPermissionTarget.MIC_RECORD -> startMicRecorderService()
            PendingPermissionTarget.FLOATING_BALL -> ensureOverlayAndShowFloatingBall()
            null -> Unit
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val shouldMoveBack = returnToPrevAppAfterProjection
        returnToPrevAppAfterProjection = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, VoiceRecorderService::class.java).apply {
                action = VoiceRecorderService.ACTION_START_INTERNAL
                putExtra(VoiceRecorderService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(VoiceRecorderService.EXTRA_RESULT_DATA, result.data)
                putExtra(VoiceRecorderService.EXTRA_OPEN_APP_ON_FINISH, shouldMoveBack)
                putExtra(VoiceRecorderService.EXTRA_VIDEO, videoImport.pendingLink != null)
            }
            videoImport.awaitingPlayback = videoImport.pendingLink != null
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (_: RuntimeException) {
                videoImport.awaitingPlayback = false
                videoImport.pendingLink = null
                if (videoImport.open) videoImport.error = R.string.internal_capture_failed
                else emitMessage(getString(R.string.internal_capture_failed))
                return@registerForActivityResult
            }
            if (shouldMoveBack) {
                moveTaskToBack(true)
            }
        } else {
            if (videoImport.pendingLink != null) videoImport.error = R.string.recording_cancelled
            videoImport.pendingLink = null
            emitMessage(getString(R.string.capture_cancelled))
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            startFloatingBallService()
        } else {
            emitMessage(getString(R.string.overlay_denied))
        }
    }

    private val bookPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportBookUri(uri)
        }
    }

    private val audioPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportAudioUri(uri)
        }
    }

    private val videoPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            stopPreviewAudio()
            videoImport.select(uri)
        }
    }

    private val customModelZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            handleImportCustomVitsZipUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        // 仅在界面回到前台 RESUMED 时拉起独立 :purify 子进程，彻底规避 Android 14/16 后台启服务限制
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                VoiceRecorderService.state.collect { recState ->
                    if (recState.videoCaptureReady && videoImport.awaitingPlayback) {
                        val target = videoImport.pendingLink
                        videoImport.awaitingPlayback = false
                        videoImport.pendingLink = null
                        if (target != null) runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target.url)).addCategory(Intent.CATEGORY_BROWSABLE))
                        }.onFailure {
                            startService(Intent(this@MainActivity, VoiceRecorderService::class.java)
                                .setAction(VoiceRecorderService.ACTION_CANCEL))
                            videoImport.error = R.string.video_open_failed
                        }
                    }
                    if (!recState.isRecording && videoImport.open &&
                        (recState.lastCaptureSilentWarning || recState.errorDetail != null ||
                            recState.statusRes == R.string.internal_capture_failed || recState.statusRes == R.string.recording_cancelled)) {
                        videoImport.error = when {
                            recState.lastCaptureSilentWarning -> R.string.video_silent
                            recState.statusRes == R.string.recording_cancelled && videoImport.error == R.string.video_open_failed ->
                                R.string.video_open_failed
                            recState.statusRes == R.string.recording_cancelled -> R.string.recording_cancelled
                            else -> R.string.internal_capture_failed
                        }
                        videoImport.pendingLink = null
                        videoImport.awaitingPlayback = false
                        VoiceRecorderService.consumeCapturedResult()
                    }
                    val rawPath = recState.lastCapturedFilePath
                    if (!rawPath.isNullOrBlank() && !isPurifyingState.value) {
                        val srcType = recState.lastCapturedSource ?: "MIC"
                        VoiceRecorderService.consumeCapturedResult(R.string.cleaning_voice)
                        if (srcType == "VIDEO") videoImport.captured(File(rawPath))
                        else launchPurifySubprocess(File(rawPath), srcType)
                    }
                }
            }
        }

        setContent {
            val themeMode by themeModeState.collectAsState()
            val isDark = themeMode == ReaderThemeMode.OBSIDIAN_NIGHT

            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                )
            }

            VoiceReadTheme(mode = themeMode) {
                VoiceReadRootHost()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        appInstance.modelManager.refreshStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        stopPreviewAudio()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val shared = runCatching {
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }.getOrNull()
            val file = shared?.takeIf { it.scheme == "content" &&
                intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 }
            val message = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(8192)?.toString()
                ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.take(8192)?.toString()
                ?: shared?.takeIf { it.scheme == "https" }?.toString().orEmpty()
            if (videoImport.share(message, file)) {
                stopPreviewAudio()
                subRouteState.value = SubRoute.None
                activeTabState.value = MainTab.STUDIO
            } else emitMessage(getString(R.string.video_busy))
            // Consume a share only once, including across activity recreation.
            setIntent(Intent(this, MainActivity::class.java))
            return
        }
        val openBookId = intent.getStringExtra("open_reader_book_id")
        if (!openBookId.isNullOrBlank()) {
            intent.removeExtra("open_reader_book_id")
            subRouteState.value = SubRoute.Reader(openBookId)
        }
        when (intent.getStringExtra("open_tab")) {
            "studio" -> {
                subRouteState.value = SubRoute.None
                activeTabState.value = MainTab.STUDIO
            }
            "models" -> {
                subRouteState.value = SubRoute.None
                activeTabState.value = MainTab.MODELS
            }
            "bookshelf" -> {
                subRouteState.value = SubRoute.None
                activeTabState.value = MainTab.BOOKSHELF
            }
        }
        if (intent.getBooleanExtra("auto_trigger_internal", false)) {
            intent.removeExtra("auto_trigger_internal")
            returnToPrevAppAfterProjection = intent.getBooleanExtra("return_to_previous_app", false)
            intent.removeExtra("return_to_previous_app")
            requestMicAndRun(PendingPermissionTarget.INTERNAL_RECORD)
        }
        if (intent.getBooleanExtra("auto_trigger_floating", false)) {
            intent.removeExtra("auto_trigger_floating")
            toggleFloatingBall(preferInternal = VoiceRecorderService.isPreferInternalCapture(this))
        }
        if (intent.getBooleanExtra("auto_trigger_mic", false)) {
            intent.removeExtra("auto_trigger_mic")
            requestMicAndRun(PendingPermissionTarget.MIC_RECORD)
        }
        if (intent.getBooleanExtra("auto_trigger_import_audio", false)) {
            intent.removeExtra("auto_trigger_import_audio")
            audioPickerLauncher.launch(arrayOf("audio/*", "video/*"))
        }
    }

    private fun emitMessage(msg: String) {
        toastMessageState.value = msg
    }

    private fun requestMicAndRun(target: PendingPermissionTarget) {
        stopPreviewAudio()
        appInstance.playbackController.stopPlaybackOnly()

        val needed = buildList {
            if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isNotEmpty()) {
            pendingPermTarget = target
            permissionLauncher.launch(needed.toTypedArray())
            return
        }
        when (target) {
            PendingPermissionTarget.INTERNAL_RECORD -> requestMediaProjectionConsent()
            PendingPermissionTarget.MIC_RECORD -> startMicRecorderService()
            PendingPermissionTarget.FLOATING_BALL -> ensureOverlayAndShowFloatingBall()
        }
    }

    private fun requestMediaProjectionConsent() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        projectionLauncher.launch(captureIntent)
    }

    private fun toggleFloatingBall(preferInternal: Boolean) {
        if (FloatingRecorderService.isOverlayRunning.value) {
            startService(Intent(this, FloatingRecorderService::class.java).setAction(FloatingRecorderService.ACTION_HIDE))
            emitMessage(getString(R.string.overlay_hidden))
            return
        }
        VoiceRecorderService.setPreferInternalCapture(this, preferInternal)
        requestMicAndRun(PendingPermissionTarget.FLOATING_BALL)
    }

    private fun ensureOverlayAndShowFloatingBall() {
        if (!Settings.canDrawOverlays(this)) {
            emitMessage(getString(R.string.overlay_permission))
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }
        startFloatingBallService()
    }

    private fun startFloatingBallService() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, FloatingRecorderService::class.java).setAction(FloatingRecorderService.ACTION_SHOW)
        )
        emitMessage(getString(R.string.overlay_shown))
    }

    private fun startMicRecorderService() {
        val intent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START_MIC
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopRecordingNow() {
        startService(Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_STOP_FINISH
        })
    }

    private fun handleImportBookUri(uri: Uri) {
        val displayName = resolveDisplayName(uri) ?: getString(R.string.untitled_book)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty() && ext !in setOf("txt", "epub")) {
            emitMessage(getString(R.string.unsupported_format, ext))
            return
        }
        lifecycleScope.launch {
            isImportingBookState.value = true
            importBookStatusState.value = getString(R.string.indexing_book, displayName.substringBeforeLast('.'))
            try {
                val book = appInstance.repository.importBookFromUri(uri, displayName)
                emitMessage(resources.getQuantityString(R.plurals.imported_book, book.totalChapters, book.title, book.totalChapters))
            } catch (t: Throwable) {
                emitMessage(getString(R.string.book_import_failed, t.message ?: t.javaClass.simpleName))
            } finally {
                isImportingBookState.value = false
                importBookStatusState.value = ""
            }
        }
    }

    private fun handleImportAudioUri(uri: Uri) {
        val displayName = resolveDisplayName(uri) ?: "imported_audio.wav"
        val ext = displayName.substringAfterLast('.', "mp4").lowercase().take(6)
        lifecycleScope.launch {
            isPurifyingState.value = true
            try {
                val tempFile = withContext(Dispatchers.IO) {
                    val dir = File(cacheDir, "imported_audio").apply { mkdirs() }
                    val dst = File(dir, "imp_${System.currentTimeMillis()}.$ext")
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(dst).use { output -> input.copyTo(output) }
                    } ?: error(getString(R.string.media_unreadable))
                    dst
                }
                launchPurifySubprocess(tempFile, "IMPORT")
            } catch (t: Throwable) {
                isPurifyingState.value = false
                emitMessage(getString(R.string.media_import_failed, t.message))
            }
        }
    }

    private fun handleImportCustomVitsZipUri(uri: Uri) {
        lifecycleScope.launch {
            emitMessage(getString(R.string.verifying_model))
            val result = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { input ->
                    appInstance.modelManager.importCustomVitsZip(input)
                } ?: Result.failure(IllegalStateException(getString(R.string.zip_unreadable)))
            }
            if (result.isSuccess) {
                appInstance.playbackController.releaseTtsMemoryNow()
                emitMessage(getString(R.string.custom_engine_enabled))
            } else {
                val failure = result.exceptionOrNull()?.message ?: getString(R.string.unknown_error)
                emitMessage(getString(R.string.model_import_failed, failure))
            }
        }
    }

    /**
     * 拉起独立短命进程 `:purify` 执行 GTCRN 去噪 + Silero VAD 优选黄金干声 + F0 性别检测，
     * 完成后 `:purify` 自动调用 `Process.killProcess()` 彻底释放全部 ONNX 内存。
     */
    private fun launchPurifySubprocess(inputFile: File, sourceType: String) {
        stopPreviewAudio()
        isPurifyingState.value = true
        val voiceId = "v_${UUID.randomUUID().toString().take(8)}"
        val outDir = File(appInstance.repository.voicesDir, voiceId).apply { mkdirs() }
        val models = appInstance.modelManager

        val rawReceiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                isPurifyingState.value = false
                if (inputFile.absolutePath.startsWith(cacheDir.absolutePath)) {
                    inputFile.delete()
                }
                if (resultCode == PurifySubprocessService.RESULT_OK && resultData != null) {
                    val cleanWav = resultData.getString(PurifySubprocessService.KEY_CLEAN_WAV).orEmpty()
                    val rawWav = resultData.getString(PurifySubprocessService.KEY_RAW_WAV).orEmpty()
                    val refText = resultData.getString(PurifySubprocessService.KEY_REF_TEXT).orEmpty()
                    val gender = resultData.getString(PurifySubprocessService.KEY_GENDER) ?: "NEUTRAL"
                    val f0Hz = resultData.getFloat(PurifySubprocessService.KEY_F0_HZ, 0f)
                    val durationSec = resultData.getFloat(PurifySubprocessService.KEY_DURATION_SEC, 0f)
                    val elapsedMs = resultData.getLong(PurifySubprocessService.KEY_ELAPSED_MS, 0L)

                    pendingDraftState.value = PendingPurifiedDraft(
                        voiceId = voiceId,
                        dirPath = outDir.absolutePath,
                        cleanWavPath = cleanWav,
                        rawWavPath = rawWav,
                        refText = refText,
                        detectedGender = gender,
                        f0MedianHz = f0Hz,
                        durationSec = durationSec,
                        sourceType = sourceType
                    )
                    emitMessage(getString(R.string.voice_extracted, elapsedMs))
                    VoiceRecorderService.consumeCapturedResult(R.string.preview_and_save)
                } else {
                    outDir.deleteRecursively()
                    val err = resultData?.getString(PurifySubprocessService.KEY_ERROR_MSG) ?: getString(R.string.cleanup_error)
                    emitMessage(getString(R.string.cleanup_failed, err))
                    VoiceRecorderService.consumeCapturedResult(R.string.capture_prompt)
                }
            }
        }

        val intent = Intent(this, PurifySubprocessService::class.java).apply {
            putExtra(PurifySubprocessService.EXTRA_INPUT_FILE, inputFile.absolutePath)
            putExtra(PurifySubprocessService.EXTRA_OUTPUT_DIR, outDir.absolutePath)
            models.gtcrnFile().takeIf { it.isFile }?.let {
                putExtra(PurifySubprocessService.EXTRA_GTCRN_PATH, it.absolutePath)
            }
            models.sileroVadFile().takeIf { it.isFile }?.let {
                putExtra(PurifySubprocessService.EXTRA_VAD_PATH, it.absolutePath)
            }
            if (models.senseVoiceModelFile().isFile && models.senseVoiceTokensFile().isFile) {
                putExtra(PurifySubprocessService.EXTRA_SV_MODEL_PATH, models.senseVoiceModelFile().absolutePath)
                putExtra(PurifySubprocessService.EXTRA_SV_TOKENS_PATH, models.senseVoiceTokensFile().absolutePath)
            }
            putExtra(PurifySubprocessService.EXTRA_RECEIVER, rawReceiver.toIpcReceiver())
        }
        runCatching {
            startService(intent)
        }.onFailure { t ->
            isPurifyingState.value = false
            outDir.deleteRecursively()
            VoiceRecorderService.consumeCapturedResult(R.string.return_to_retry)
            emitMessage(getString(R.string.cleanup_start_failed, t.message))
        }
    }

    private fun togglePreviewAudio(path: String) {
        if (path.isBlank() || !File(path).isFile) {
            emitMessage(getString(R.string.audio_not_found))
            return
        }
        if (playingPreviewPathState.value == path) {
            stopPreviewAudio()
            return
        }
        stopPreviewAudio()
        appInstance.playbackController.stopPlaybackOnly()
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener { stopPreviewAudio() }
                setOnErrorListener { _, _, _ ->
                    stopPreviewAudio()
                    true
                }
                prepare()
                start()
            }
            previewPlayer = mp
            playingPreviewPathState.value = path
        }.onFailure {
            stopPreviewAudio()
            emitMessage(getString(R.string.preview_failed, it.message))
        }
    }

    private fun stopPreviewAudio() {
        runCatching {
            previewPlayer?.stop()
            previewPlayer?.release()
        }
        previewPlayer = null
        playingPreviewPathState.value = null
    }

    private fun resolveDisplayName(uri: Uri): String? {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    @Composable
    private fun VoiceReadRootHost() {
        val colors = LocalVoiceReadColors.current
        val scope = rememberCoroutineScope()
        var modelGroup by rememberSaveable { mutableStateOf(ModelGroup.SPEECH) }
        var returnToCast by remember { mutableStateOf<SubRoute.CastMapping?>(null) }
        val snackbarHostState = remember { SnackbarHostState() }

        val activeTab by activeTabState.collectAsState()
        val subRoute by subRouteState.collectAsState()
        val themeMode by themeModeState.collectAsState()

        val books by appInstance.repository.booksFlow.collectAsState(initial = emptyList())
        val voices by appInstance.repository.voicesFlow.collectAsState(initial = emptyList())
        val castVoices by appInstance.repository.castVoicesFlow.collectAsState(initial = null)
        val recorderState by VoiceRecorderService.state.collectAsState()
        val isFloatingBallActive by FloatingRecorderService.isOverlayRunning.collectAsState()
        val playbackState by appInstance.playbackController.state.collectAsState()
        val modelPacks by appInstance.modelManager.packs.collectAsState()
        val activeTtsEngineId by appInstance.modelManager.activeTtsEngineId.collectAsState()

        val isImporting by isImportingBookState.collectAsState()
        val importStatus by importBookStatusState.collectAsState()
        val isPurifying by isPurifyingState.collectAsState()
        val pendingDraft by pendingDraftState.collectAsState()
        val playingPreviewPath by playingPreviewPathState.collectAsState()
        val pendingBind by pendingBindState.collectAsState()
        val toastMsg by toastMessageState.collectAsState()
        val audioCacheRevision by appInstance.audioCache.revision.collectAsState()
        var audioCacheBytes by remember { mutableStateOf(0L) }

        LaunchedEffect(audioCacheRevision, activeTab) {
            audioCacheBytes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                appInstance.audioCache.totalCacheBytes()
            }
        }

        LaunchedEffect(toastMsg) {
            val m = toastMsg
            if (!m.isNullOrBlank()) {
                toastMessageState.value = null
                snackbarHostState.showSnackbar(m)
            }
        }

        if (videoImport.open) {
            VideoImportDialog(videoImport, modelPacks, recorderState, playingPreviewPath,
                onChoose = { videoPicker.launch(arrayOf("audio/*", "video/*")) },
                onCapture = { link ->
                    // Do not let a previous failed capture replay on resume and clear this link.
                    if (VoiceRecorderService.state.value.lastCapturedFilePath == null) {
                        VoiceRecorderService.consumeCapturedResult()
                    }
                    videoImport.error = 0
                    videoImport.pendingLink = link
                    returnToPrevAppAfterProjection = false
                    requestMicAndRun(PendingPermissionTarget.INTERNAL_RECORD)
                },
                onStop = ::stopRecordingNow,
                onCancelCapture = {
                    startService(Intent(this, VoiceRecorderService::class.java).setAction(VoiceRecorderService.ACTION_CANCEL))
                },
                onPreview = ::togglePreviewAudio, stopPreview = ::stopPreviewAudio)
        }

        BackHandler(enabled = subRoute != SubRoute.None || activeTab != MainTab.BOOKSHELF) {
            when (val r = subRoute) {
                is SubRoute.CastMapping -> {
                    subRouteState.value = if (r.returnToReader) SubRoute.Reader(r.bookId) else SubRoute.None
                }
                is SubRoute.Reader -> {
                    subRouteState.value = SubRoute.None
                }
                SubRoute.None -> {
                    if (activeTab == MainTab.MODELS) returnToCast?.let { subRouteState.value = it }
                    returnToCast = null
                    activeTabState.value = MainTab.BOOKSHELF
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            AnimatedContent(
                targetState = subRoute,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "rootRoute",
                modifier = Modifier.fillMaxSize()
            ) { route ->
                when (route) {
                    SubRoute.None -> {
                        MainTabsContainer(
                            activeTab = activeTab,
                            modelGroup = modelGroup,
                            onModelGroup = { modelGroup = it },
                            books = books,
                            voices = voices,
                            recorderState = recorderState,
                            isFloatingBallActive = isFloatingBallActive,
                            playbackState = playbackState,
                            modelPacks = modelPacks,
                            activeTtsEngineId = activeTtsEngineId,
                            audioCacheBytes = audioCacheBytes,
                            isImporting = isImporting,
                            importStatus = importStatus,
                            isPurifying = isPurifying,
                            pendingDraft = pendingDraft,
                            playingPreviewPath = playingPreviewPath,
                            pendingBind = pendingBind,
                            onSelectTab = { tab ->
                                if (tab != MainTab.MODELS) returnToCast = null
                                activeTabState.value = tab
                                if (tab == MainTab.MODELS) appInstance.modelManager.refreshStatus()
                            },
                            onDismissPendingBind = { pendingBindState.value = null },
                            onImportBook = {
                                bookPickerLauncher.launch(
                                    arrayOf("text/plain", "application/epub+zip", "application/octet-stream", "*/*")
                                )
                            },
                            onOpenBook = { book -> subRouteState.value = SubRoute.Reader(book.id) },
                            onOpenCast = { book -> subRouteState.value = SubRoute.CastMapping(book.id, returnToReader = false) },
                            onDeleteBook = { book ->
                                scope.launch {
                                    if (playbackState.bookId == book.id) {
                                        appInstance.playbackController.stopPlaybackOnly()
                                    }
                                    appInstance.repository.deleteBook(book)
                                    emitMessage(getString(R.string.book_removed, book.title))
                                }
                            },
                            onStartInternal = {
                                returnToPrevAppAfterProjection = false
                                requestMicAndRun(PendingPermissionTarget.INTERNAL_RECORD)
                            },
                            onStartMic = { requestMicAndRun(PendingPermissionTarget.MIC_RECORD) },
                            onToggleFloatingBall = { preferInternal -> toggleFloatingBall(preferInternal) },
                            onStopRecord = { stopRecordingNow() },
                            onImportAudio = { audioPickerLauncher.launch(arrayOf("audio/*", "video/*")) },
                            onTogglePreview = { togglePreviewAudio(it) },
                            onSaveDraft = { draft, name, gender, refText, useFullbandRaw ->
                                scope.launch {
                                    stopPreviewAudio()
                                    val chosenWav = if (useFullbandRaw && File(draft.rawWavPath).isFile) {
                                        draft.rawWavPath
                                    } else {
                                        draft.cleanWavPath
                                    }
                                    val altWav = if (chosenWav == draft.rawWavPath) draft.cleanWavPath else draft.rawWavPath
                                    val profile = VoiceProfileEntity(
                                        id = draft.voiceId,
                                        customName = name,
                                        gender = gender,
                                        f0MedianHz = draft.f0MedianHz,
                                        isBuiltIn = false,
                                        isNarratorPreferred = (gender == "NEUTRAL"),
                                        sourceType = draft.sourceType,
                                        dirPath = draft.dirPath,
                                        cleanWavPath = chosenWav,
                                        rawWavPath = altWav,
                                        refText = refText,
                                        durationSec = draft.durationSec
                                    )
                                    appInstance.repository.saveVoiceProfile(profile)
                                    pendingDraftState.value = null

                                    val bind = pendingBindState.value
                                    if (bind != null) {
                                        appInstance.repository.assignVoiceToCharacter(
                                            bind.bookId, bind.characterId, profile.id
                                        )
                                        pendingBindState.value = null
                                        subRouteState.value = SubRoute.CastMapping(bind.bookId, bind.returnToReader)
                                        emitMessage(getString(R.string.saved_and_assigned, name, bind.characterName))
                                    } else {
                                        val modeTag = if (useFullbandRaw) getString(R.string.original_track) else getString(R.string.denoised_track)
                                        emitMessage(getString(R.string.voice_saved, name, modeTag))
                                    }
                                }
                            },
                            onDiscardDraft = {
                                stopPreviewAudio()
                                pendingDraftState.value?.let { File(it.dirPath).deleteRecursively() }
                                pendingDraftState.value = null
                            },
                            onEditVoiceMeta = { id, name, gender, refText ->
                                scope.launch {
                                    appInstance.repository.updateVoiceMeta(id, name, gender, refText)
                                    emitMessage(getString(R.string.voice_updated, name))
                                }
                            },
                            onDeleteVoice = { voice ->
                                scope.launch {
                                    if (playingPreviewPathState.value == voice.cleanWavPath) stopPreviewAudio()
                                    appInstance.repository.deleteVoiceProfile(voice)
                                    emitMessage(getString(R.string.voice_deleted, voice.customName))
                                }
                            },
                            onToggleMirror = { appInstance.modelManager.setUseMirror(it) },
                            onSelectTtsEngine = { packId ->
                                appInstance.modelManager.selectActiveTtsEngine(packId)
                                appInstance.playbackController.releaseTtsMemoryNow()
                                val label = getString(ModelDownloadManager.engineNameRes(packId))
                                emitMessage(getString(R.string.engine_switched, label))
                            },
                            onDownloadPack = { packId ->
                                scope.launch { appInstance.modelManager.downloadPack(packId) }
                            },
                            onImportLocalPack = { packId ->
                                if (packId == com.voiceread.app.service.ModelDownloadManager.PACK_TTS_CUSTOM_VITS) {
                                    customModelZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                                }
                            },
                            onDeletePack = { packId ->
                                val analysis = appInstance.repository.analysis.state.value
                                if (analysis.running && analysis.mode == packId) {
                                    emitMessage(getString(R.string.director_in_use))
                                } else {
                                    appInstance.modelManager.deletePack(packId)
                                    emitMessage(getString(R.string.models_deleted))
                                }
                            },
                            onReleaseTtsMemory = {
                                appInstance.playbackController.releaseTtsMemoryNow()
                                emitMessage(getString(R.string.memory_released))
                            },
                            onClearAudioCache = {
                                scope.launch(Dispatchers.IO) {
                                    appInstance.audioCache.clearAllCache()
                                }
                                emitMessage(getString(R.string.cache_cleared))
                            },
                            onOpenPlayingReader = { bid -> subRouteState.value = SubRoute.Reader(bid) },
                            onToggleMiniPause = {
                                if (playbackState.isPlaying) {
                                    appInstance.playbackController.stopPlaybackOnly()
                                } else {
                                    playbackState.bookId?.let { bid -> subRouteState.value = SubRoute.Reader(bid) }
                                }
                            }
                        )
                    }

                    is SubRoute.Reader -> castVoices?.let { playable ->
                        ReaderRouteHost(
                            bookId = route.bookId,
                            playCast = route.playCast,
                            voices = playable,
                            playbackState = playbackState,
                            modelPacks = modelPacks,
                            activeTtsEngineId = activeTtsEngineId,
                            themeMode = themeMode,
                            onBack = { subRouteState.value = SubRoute.None },
                            onOpenCast = { subRouteState.value = SubRoute.CastMapping(route.bookId, returnToReader = true) },
                            onSelectTtsEngine = { packId ->
                                appInstance.modelManager.selectActiveTtsEngine(packId)
                                appInstance.playbackController.releaseTtsMemoryNow()
                                val label = getString(ModelDownloadManager.engineNameRes(packId))
                                emitMessage(getString(R.string.switched_to, label))
                            },
                            onChangeTheme = { themeModeState.value = it },
                            onChangeLang = { appInstance.playbackController.setLanguageOverride(it) },
                            onChangeSpeed = { spd ->
                                appInstance.playbackController.setPlaybackSpeed(spd)
                                val speed = NumberFormat.getInstance(resources.configuration.locales[0]).format(spd)
                                emitMessage(getString(R.string.speed_changed, speed))
                            },
                            onChangeDspPreset = { presetId ->
                                appInstance.playbackController.setDspPreset(presetId)
                                val label = com.voiceread.tts.DspPreset.fromId(presetId).displayName
                                emitMessage(getString(R.string.profile_changed, label))
                            },
                            onChangeCustomVoiceMode = { mode ->
                                appInstance.playbackController.setCustomVoiceMode(mode)
                                val label = if (activeTtsEngineId == ModelDownloadManager.PACK_TTS_MILI) {
                                    playable.getOrNull(mode)?.customName ?: getString(R.string.cast_per_character)
                                } else when (mode) {
                                    0 -> getString(R.string.builtin_clear)
                                    1 -> getString(R.string.builtin_gentle)
                                    else -> getString(R.string.cast_per_character)
                                }
                                emitMessage(getString(R.string.voice_mode, label))
                            }
                        )
                    }

                    is SubRoute.CastMapping -> castVoices?.let { playable ->
                        CastMappingRouteHost(
                            bookId = route.bookId,
                            voices = playable,
                            usesRecordings = activeTtsEngineId == ModelDownloadManager.PACK_TTS_17B_HQ,
                            playingPreviewPath = playingPreviewPath,
                            onBack = {
                                stopPreviewAudio()
                                subRouteState.value = if (route.returnToReader) {
                                    SubRoute.Reader(route.bookId)
                                } else SubRoute.None
                            },
                            onTogglePreview = { togglePreviewAudio(it) },
                            onGoRecordNewVoice = { charId, charName ->
                                stopPreviewAudio()
                                pendingBindState.value = PendingCharacterBind(
                                    bookId = route.bookId,
                                    characterId = charId,
                                    characterName = charName,
                                    returnToReader = route.returnToReader
                                )
                                subRouteState.value = SubRoute.None
                                activeTabState.value = MainTab.STUDIO
                            },
                            onDirectorModels = {
                                stopPreviewAudio()
                                returnToCast = route
                                modelGroup = ModelGroup.DIRECTOR
                                appInstance.modelManager.refreshStatus()
                                activeTabState.value = MainTab.MODELS
                                subRouteState.value = SubRoute.None
                            },
                            onStartReading = {
                                stopPreviewAudio()
                                appInstance.repository.analysis.pause()
                                appInstance.playbackController.stopPlaybackOnly()
                                appInstance.playbackController.setCustomVoiceMode(-1)
                                subRouteState.value = SubRoute.Reader(route.bookId, playCast = true)
                            }
                        )
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp, start = 16.dp, end = 16.dp)
            )
        }
    }

    @Composable
    private fun MainTabsContainer(
        activeTab: MainTab,
        modelGroup: ModelGroup,
        onModelGroup: (ModelGroup) -> Unit,
        books: List<BookEntity>,
        voices: List<VoiceProfileEntity>,
        recorderState: com.voiceread.app.service.RecorderUiState,
        isFloatingBallActive: Boolean,
        playbackState: com.voiceread.app.service.PlaybackUiState,
        modelPacks: List<com.voiceread.app.service.ModelPackUiState>,
        activeTtsEngineId: String,
        audioCacheBytes: Long,
        isImporting: Boolean,
        importStatus: String,
        isPurifying: Boolean,
        pendingDraft: PendingPurifiedDraft?,
        playingPreviewPath: String?,
        pendingBind: PendingCharacterBind?,
        onSelectTab: (MainTab) -> Unit,
        onDismissPendingBind: () -> Unit,
        onImportBook: () -> Unit,
        onOpenBook: (BookEntity) -> Unit,
        onOpenCast: (BookEntity) -> Unit,
        onDeleteBook: (BookEntity) -> Unit,
        onStartInternal: () -> Unit,
        onStartMic: () -> Unit,
        onToggleFloatingBall: (Boolean) -> Unit,
        onStopRecord: () -> Unit,
        onImportAudio: () -> Unit,
        onTogglePreview: (String) -> Unit,
        onSaveDraft: (PendingPurifiedDraft, String, String, String, Boolean) -> Unit,
        onDiscardDraft: () -> Unit,
        onEditVoiceMeta: (String, String, String, String) -> Unit,
        onDeleteVoice: (VoiceProfileEntity) -> Unit,
        onToggleMirror: (Boolean) -> Unit,
        onSelectTtsEngine: (String) -> Unit,
        onDownloadPack: (String) -> Unit,
        onImportLocalPack: (String) -> Unit,
        onDeletePack: (String) -> Unit,
        onReleaseTtsMemory: () -> Unit,
        onClearAudioCache: () -> Unit,
        onOpenPlayingReader: (String) -> Unit,
        onToggleMiniPause: () -> Unit
    ) {
        val colors = LocalVoiceReadColors.current

        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 当从「角色配音台」跳过来现场录声时，顶部展示清晰的自动绑定提醒条
                AnimatedVisibility(visible = pendingBind != null && activeTab == MainTab.STUDIO) {
                    pendingBind?.let { pb ->
                        Surface(
                            color = colors.accentSoft,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = getString(R.string.pending_assignment, pb.characterName),
                                    color = colors.accent,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = onDismissPendingBind, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Rounded.Close, getString(R.string.cancel_assignment), tint = colors.accent, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }

                AnimatedContent(
                    targetState = activeTab,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "mainTab",
                    modifier = Modifier.weight(1f)
                ) { tab ->
                    when (tab) {
                        MainTab.BOOKSHELF -> BookshelfScreen(
                            books = books,
                            isImporting = isImporting,
                            importStatus = importStatus,
                            onImportBookClick = onImportBook,
                            onOpenBook = onOpenBook,
                            onOpenCast = onOpenCast,
                            onDeleteBook = onDeleteBook
                        )
                        MainTab.STUDIO -> VoiceStudioScreen(
                            voices = voices,
                            builtInVoices = miliVoices(this@MainActivity) + if (appInstance.modelManager.isBertCustomVitsReady()) {
                                TtsPlaybackController.builtInBertVoices(this@MainActivity)
                            } else emptyList(),
                            recorderState = recorderState,
                            isFloatingBallActive = isFloatingBallActive,
                            defaultFullbandRaw = VoiceRecorderService.isDefaultFullband(this@MainActivity),
                            isPurifying = isPurifying,
                            pendingDraft = pendingDraft,
                            playingPreviewPath = playingPreviewPath,
                            onStartInternalRecord = onStartInternal,
                            onStartMicRecord = onStartMic,
                            onToggleFloatingBall = onToggleFloatingBall,
                            onStopRecord = onStopRecord,
                            onImportAudioFile = onImportAudio,
                            onVideoImport = {
                                stopPreviewAudio()
                                videoImport.open = true
                            },
                            onTogglePreviewAudio = onTogglePreview,
                            onSaveDraftVoice = onSaveDraft,
                            onDiscardDraft = onDiscardDraft,
                            onEditVoiceMeta = onEditVoiceMeta,
                            onDeleteVoice = onDeleteVoice
                        )
                        MainTab.MODELS -> ModelHubScreen(
                            group = modelGroup,
                            onGroup = onModelGroup,
                            mirrorEnabled = appInstance.modelManager.useMirrorSource,
                            packs = modelPacks,
                            activeTtsEngineId = activeTtsEngineId,
                            ttsProcessAlive = playbackState.ttsProcessAlive,
                            audioCacheBytes = audioCacheBytes,
                            onToggleMirror = onToggleMirror,
                            onSelectTtsEngine = onSelectTtsEngine,
                            onDownloadPack = onDownloadPack,
                            onImportLocalPack = onImportLocalPack,
                            onDeletePack = onDeletePack,
                            onReleaseTtsMemory = onReleaseTtsMemory,
                            onClearAudioCache = onClearAudioCache
                        )
                    }
                }
            }

            // 底部极简暖色磨砂三标签导航胶囊（播放状态已移至手机最顶行摄像头同排，零遮挡页面操作）
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                FloatingPillNavBar(
                    activeTab = activeTab,
                    onSelect = onSelectTab
                )
            }
        }
    }

    @Composable
    private fun ReaderRouteHost(
        bookId: String,
        playCast: Boolean,
        voices: List<VoiceProfileEntity>,
        playbackState: com.voiceread.app.service.PlaybackUiState,
        modelPacks: List<com.voiceread.app.service.ModelPackUiState>,
        activeTtsEngineId: String,
        themeMode: ReaderThemeMode,
        onBack: () -> Unit,
        onOpenCast: () -> Unit,
        onSelectTtsEngine: (String) -> Unit,
        onChangeTheme: (ReaderThemeMode) -> Unit,
        onChangeLang: (String) -> Unit,
        onChangeSpeed: (Float) -> Unit,
        onChangeDspPreset: (String) -> Unit,
        onChangeCustomVoiceMode: (Int) -> Unit
    ) {
        val scope = rememberCoroutineScope()
        val bookFlow = remember(bookId) { appInstance.repository.observeBook(bookId) }
        val charsFlow = remember(bookId) { appInstance.repository.observeCharacters(bookId) }

        val book by bookFlow.collectAsState(initial = null)
        val storedCharacters by charsFlow.collectAsState(initial = emptyList())
        val characters = remember(storedCharacters, voices, book?.castTopX) {
            storedCharacters.withPlayableVoices(voices, book?.castTopX ?: 1)
        }
        val audioCacheRevision by appInstance.audioCache.revision.collectAsState()

        var chapters by remember(bookId) { mutableStateOf<List<BookChapterEntity>>(emptyList()) }
        var currentChapterIdx by remember(bookId) { mutableIntStateOf(-1) }
        var scriptLines by remember(bookId) { mutableStateOf<List<ScriptLine>>(emptyList()) }
        var chapterCachedCount by remember(bookId) { mutableIntStateOf(0) }

        val downloadedEngines = remember(modelPacks) {
            modelPacks
                .filter { it.category == com.voiceread.app.service.ModelPackCategory.TTS_CORE && it.isDownloaded }
                .map { it.id to getString(ModelDownloadManager.engineShortNameRes(it.id)) }
        }

        LaunchedEffect(bookId) {
            chapters = appInstance.repository.getChapters(bookId)
            // 打开书即静默预热本地 TTS 引擎，大幅缩短首次点击播放的等待时间
            appInstance.playbackController.prewarmEngine()
        }

        LaunchedEffect(book?.id) {
            val b = book
            if (b != null && currentChapterIdx < 0) {
                currentChapterIdx = b.lastChapterIndex.coerceIn(0, (b.totalChapters - 1).coerceAtLeast(0))
            }
        }

        val activeChapterIdx = currentChapterIdx.coerceAtLeast(0)

        LaunchedEffect(book?.id, book?.castTopX, book?.castAnalysisMode, currentChapterIdx, storedCharacters) {
            val b = book ?: return@LaunchedEffect
            if (currentChapterIdx < 0) return@LaunchedEffect
            scriptLines = emptyList()
            scriptLines = appInstance.repository.loadChapterScript(b, activeChapterIdx)
        }

        LaunchedEffect(
            book?.id,
            activeChapterIdx,
            scriptLines,
            characters,
            voices,
            activeTtsEngineId,
            playbackState.languageOverride,
            playbackState.playbackSpeed,
            playbackState.voiceMode(activeTtsEngineId),
            audioCacheRevision
        ) {
            val b = book ?: return@LaunchedEffect
            if (scriptLines.isEmpty()) {
                chapterCachedCount = 0
                return@LaunchedEffect
            }
            chapterCachedCount = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val keys = appInstance.playbackController.buildChapterCacheKeys(
                    bookId = b.id,
                    chapterIndex = activeChapterIdx,
                    scriptLines = scriptLines,
                    characters = characters,
                    voices = voices
                )
                appInstance.audioCache.countCached(keys)
            }
        }

        fun launchPlaybackForChapter(targetBook: BookEntity, chIdx: Int, startOrder: Int) {
            scope.launch {
                appInstance.repository.analysis.pauseForPlayback()
                val lines = if (chIdx == activeChapterIdx && scriptLines.isNotEmpty()) {
                    scriptLines
                } else {
                    appInstance.repository.loadChapterScript(targetBook, chIdx)
                }
                val chTitle = chapters.getOrNull(chIdx)?.title ?: getString(R.string.chapter, chIdx + 1)
                appInstance.playbackController.startChapterPlayback(
                    bookId = targetBook.id,
                    bookTitle = targetBook.title,
                    chapterIndex = chIdx,
                    chapterTitle = chTitle,
                    scriptLines = lines,
                    startFromOrder = startOrder,
                    characters = characters,
                    voices = voices,
                    onChapterFinished = {
                        val nextIdx = chIdx + 1
                        if (nextIdx < chapters.size) {
                            currentChapterIdx = nextIdx
                            launchPlaybackForChapter(targetBook, nextIdx, 0)
                        }
                    }
                )
            }
        }

        val currentBook = book ?: return

        val sameChapter = playbackState.bookId == bookId && playbackState.chapterIndex == activeChapterIdx
        val resumeFrom = if (sameChapter && playbackState.currentLineOrder >= 0) playbackState.currentLineOrder
            else if (currentBook.lastChapterIndex == activeChapterIdx) currentBook.lastLineOrder.coerceAtLeast(0)
            else 0
        LaunchedEffect(playCast, scriptLines, chapters, characters) {
            if (playCast && scriptLines.isNotEmpty() && chapters.isNotEmpty() && characters.isNotEmpty()) {
                subRouteState.value = SubRoute.Reader(bookId)
                launchPlaybackForChapter(currentBook, activeChapterIdx, resumeFrom)
            }
        }

        ReaderScreen(
            book = currentBook,
            presetVoices = voices.filter { it.isBuiltIn }.map { it.customName },
            chapters = chapters,
            currentChapterIndex = activeChapterIdx,
            scriptLines = scriptLines,
            characters = characters,
            playback = playbackState,
            themeMode = themeMode,
            chapterCachedCount = chapterCachedCount,
            activeTtsEngineId = activeTtsEngineId,
            downloadedEngines = downloadedEngines,
            onBack = onBack,
            onSelectChapter = { idx ->
                currentChapterIdx = idx
                scope.launch { appInstance.repository.updateProgress(currentBook.id, idx, 0) }
                if (playbackState.isPlaying && playbackState.bookId == currentBook.id) {
                    launchPlaybackForChapter(currentBook, idx, 0)
                }
            },
            onOpenCastMapping = onOpenCast,
            onPlayFromLine = { lineOrder ->
                launchPlaybackForChapter(currentBook, activeChapterIdx, lineOrder)
            },
            onTogglePlayPause = {
                if (playbackState.isPlaying) {
                    appInstance.playbackController.stopPlaybackOnly()
                } else {
                    launchPlaybackForChapter(currentBook, activeChapterIdx, resumeFrom)
                }
            },
            onTogglePrecacheChapter = {
                val isPrecachingThis = playbackState.isPrecaching &&
                    playbackState.precacheBookId == currentBook.id &&
                    playbackState.precacheChapterIndex == activeChapterIdx
                if (isPrecachingThis) {
                    appInstance.playbackController.cancelPrecache()
                } else {
                    appInstance.repository.analysis.pause()
                    appInstance.playbackController.startChapterPrecache(
                        bookId = currentBook.id,
                        bookTitle = currentBook.title,
                        chapterIndex = activeChapterIdx,
                        scriptLines = scriptLines,
                        characters = characters,
                        voices = voices
                    )
                }
            },
            onSelectTtsEngine = onSelectTtsEngine,
            onOverrideLineSpeaker = { lineOrder, charId ->
                scope.launch {
                    appInstance.repository.overrideLineSpeaker(currentBook.id, activeChapterIdx, lineOrder, charId)
                    if (currentChapterIdx != activeChapterIdx) return@launch
                    val updated = appInstance.repository.loadChapterScript(currentBook, activeChapterIdx)
                    if (currentChapterIdx != activeChapterIdx) return@launch
                    scriptLines = updated
                    val state = appInstance.playbackController.state.value
                    if (state.isPlaying && state.bookId == bookId && state.chapterIndex == activeChapterIdx) {
                        launchPlaybackForChapter(currentBook, activeChapterIdx, state.currentLineOrder)
                    }
                    emitMessage(getString(R.string.speaker_updated))
                }
            },
            onChangeTheme = onChangeTheme,
            onChangeLangOverride = onChangeLang,
            onChangeSpeed = onChangeSpeed,
            onChangeDspPreset = onChangeDspPreset,
            onChangeCustomVoiceMode = onChangeCustomVoiceMode
        )
    }

    @Composable
    private fun CastMappingRouteHost(
        bookId: String,
        voices: List<VoiceProfileEntity>,
        usesRecordings: Boolean,
        playingPreviewPath: String?,
        onBack: () -> Unit,
        onTogglePreview: (String) -> Unit,
        onGoRecordNewVoice: (characterId: String, characterName: String) -> Unit,
        onDirectorModels: () -> Unit,
        onStartReading: () -> Unit
    ) {
        val scope = rememberCoroutineScope()
        val bookFlow = remember(bookId) { appInstance.repository.observeBook(bookId) }
        val charsFlow = remember(bookId) { appInstance.repository.observeCharacters(bookId) }

        val book by bookFlow.collectAsState(initial = null)
        val storedCharacters by charsFlow.collectAsState(initial = emptyList())
        val characters = remember(storedCharacters, voices, book?.castTopX) {
            storedCharacters.withPlayableVoices(voices, book?.castTopX ?: 1)
        }
        val currentBook = book ?: return
        val analysis = appInstance.repository.analysis
        val analysisState by analysis.state.collectAsState()
        var saved by remember(bookId) { mutableStateOf<AnalysisState?>(null) }
        LaunchedEffect(bookId, analysisState.running, currentBook.castAnalysisMode) {
            if (!analysisState.running) saved = appInstance.repository.pendingAnalysis(currentBook)
        }
        val packs by appInstance.modelManager.packs.collectAsState()
        val edits = remember(bookId) { Mutex() }
        var scanning by remember(bookId) { mutableStateOf(false) }
        fun save(action: suspend () -> Unit) {
            scope.launch { edits.withLock { action() } }
        }
        val missingVoice = if (usesRecordings) R.string.record_first else R.string.setup_engine

        CastMappingScreen(
            book = currentBook,
            characters = characters,
            voices = voices,
            usesRecordings = usesRecordings,
            scanning = scanning,
            directorPacks = packs.filter { it.category == ModelPackCategory.AI_DIRECTOR },
            onDirectorModels = { save { onDirectorModels() } },
            analysis = if (analysisState.running || analysisState.bookId == bookId) analysisState
                else saved ?: AnalysisState(),
            onAnalyze = { model ->
                save {
                    appInstance.playbackController.releaseTtsMemoryNow()
                    analysis.start(currentBook, model)
                }
            },
            onPauseAnalysis = analysis::pause,
            playingPreviewPath = playingPreviewPath,
            onBack = { save { onBack() } },
            onTopXChanged = { topX ->
                save { appInstance.repository.updateBookTopX(currentBook.id, topX) }
            },
            onRescan = {
                scanning = true
                save {
                    try {
                        val count = appInstance.repository.rescanCharacters(currentBook)
                        emitMessage(getString(R.string.rescan_result, count))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emitMessage(getString(R.string.rescan_failed))
                    } finally {
                        scanning = false
                    }
                }
            },
            onAutoAssignClick = {
                save {
                    if (voices.isEmpty()) {
                        emitMessage(getString(missingVoice))
                    } else {
                        appInstance.repository.autoAssignCastVoices(currentBook.id)
                        emitMessage(getString(R.string.cast_assigned))
                    }
                }
            },
            onAssignVoice = { charId, voiceId ->
                save { appInstance.repository.assignVoiceToCharacter(currentBook.id, charId, voiceId) }
            },
            onToggleCharacterGender = { charId, currentGender ->
                save { appInstance.repository.toggleCharacterGender(currentBook.id, charId, currentGender) }
            },
            onTogglePreviewVoice = onTogglePreview,
            onGoRecordNewVoice = { charId ->
                val charName = characters.firstOrNull { it.characterId == charId }?.canonicalName ?: getString(R.string.character)
                onGoRecordNewVoice(charId, charName)
            },
            onStartMultiVoiceReading = {
                if (voices.isEmpty()) emitMessage(getString(missingVoice)) else save { onStartReading() }
            }
        )
    }

    @Composable
    private fun FloatingPillNavBar(
        activeTab: MainTab,
        onSelect: (MainTab) -> Unit
    ) {
        val colors = LocalVoiceReadColors.current
        val haptics = LocalHapticFeedback.current
        val tabs = MainTab.entries
        val activeIndex = tabs.indexOf(activeTab).coerceAtLeast(0)

        var pillWidthPx by remember { mutableIntStateOf(0) }
        var dragTotalX by remember { mutableStateOf(0f) }
        var dragChangedTab by remember { mutableStateOf(false) }

        Surface(
            shape = RoundedCornerShape(30.dp),
            color = colors.chromeSurface.copy(alpha = 0.96f),
            border = BorderStroke(0.8.dp, colors.hairline),
            shadowElevation = 6.dp,
            modifier = Modifier
                .width(304.dp)
                .height(54.dp)
                .onSizeChanged { pillWidthPx = it.width }
                .pointerInput(activeTab) {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            dragTotalX = 0f
                            dragChangedTab = false
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            dragTotalX += dragAmount
                            if (pillWidthPx > 0) {
                                val x = change.position.x.coerceIn(0f, pillWidthPx - 1f)
                                val hoveredIdx = ((x / pillWidthPx) * tabs.size).toInt().coerceIn(0, tabs.lastIndex)
                                val targetTab = tabs[hoveredIdx]
                                if (targetTab != activeTab) {
                                    dragChangedTab = true
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(targetTab)
                                }
                            }
                        },
                        onDragEnd = {
                            if (!dragChangedTab && kotlin.math.abs(dragTotalX) > 32f) {
                                val nextIdx = if (dragTotalX > 0f) {
                                    (activeIndex + 1).coerceAtMost(tabs.lastIndex)
                                } else {
                                    (activeIndex - 1).coerceAtLeast(0)
                                }
                                if (nextIdx != activeIndex) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(tabs[nextIdx])
                                }
                            }
                        }
                    )
                }
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 6.dp, vertical = 5.dp)
            ) {
                val slotWidth = maxWidth / tabs.size
                val indicatorOffset by animateDpAsState(
                    targetValue = slotWidth * activeIndex,
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    label = "pillNavOffset"
                )

                // 丝滑跟手滑动指示胶囊
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .width(slotWidth)
                        .fillMaxHeight()
                        .background(colors.accentSoft, RoundedCornerShape(22.dp))
                )

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    tabs.forEach { tab ->
                        val selected = tab == activeTab
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    if (!selected) {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onSelect(tab)
                                    }
                                },
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = stringResource(tab.labelRes),
                                tint = if (selected) colors.accent else colors.textSecondary,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = stringResource(tab.labelRes),
                                color = if (selected) colors.accent else colors.textSecondary,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 将本地 ResultReceiver 子类转为可跨进程 (:main -> :purify) 传递的框架层 Binder Proxy，
 * 避免远端进程反序列化自定义匿名子类时抛出 BadParcelableException。
 */
private fun ResultReceiver.toIpcReceiver(): ResultReceiver {
    val parcel = Parcel.obtain()
    return try {
        this.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        ResultReceiver.CREATOR.createFromParcel(parcel)
    } finally {
        parcel.recycle()
    }
}
