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
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.voiceread.app.service.FloatingRecorderService
import com.voiceread.app.service.VoiceRecorderService
import com.voiceread.app.ui.screens.BookshelfScreen
import com.voiceread.app.ui.screens.CastMappingScreen
import com.voiceread.app.ui.screens.ModelHubScreen
import com.voiceread.app.ui.screens.PendingPurifiedDraft
import com.voiceread.app.ui.screens.ReaderScreen
import com.voiceread.app.ui.screens.VoiceStudioScreen
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.app.ui.theme.ReaderThemeMode
import com.voiceread.app.ui.theme.VoiceReadTheme
import com.voiceread.book.tr
import com.voiceread.cast.ScriptLine
import com.voiceread.purify.PurifySubprocessService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

private enum class MainTab(val label: String, val icon: ImageVector) {
    BOOKSHELF(tr("书架", "Library"), Icons.Rounded.AutoStories),
    STUDIO(tr("声线", "Voices"), Icons.Rounded.GraphicEq),
    MODELS(tr("模型", "Models"), Icons.Rounded.Memory)
}

private sealed interface SubRoute {
    data object None : SubRoute
    data class Reader(val bookId: String) : SubRoute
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
            emitMessage(tr("需要麦克风权限才能录声，请在弹窗中允许", "Microphone permission is needed to record. Please allow it in the prompt."))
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
            }
            ContextCompat.startForegroundService(this, intent)
            if (shouldMoveBack) {
                moveTaskToBack(true)
            }
        } else {
            emitMessage(tr("已取消内录确认，可左滑切换「麦克风」或「导入文件」", "Internal capture cancelled. Swipe to “Microphone” or “Import file” instead."))
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            startFloatingBallService()
        } else {
            emitMessage(tr("未开启悬浮窗权限，你仍可直接点击界面按钮录声", "Overlay permission is off. You can still record with the on-screen button."))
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
                    val rawPath = recState.lastCapturedFilePath
                    if (!rawPath.isNullOrBlank() && !isPurifyingState.value) {
                        val srcType = recState.lastCapturedSource ?: "MIC"
                        VoiceRecorderService.consumeCapturedResult(tr("正在独立进程净化人声并识别男女声…", "Cleaning the recording and detecting the voice type…"))
                        launchPurifySubprocess(File(rawPath), srcType)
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
            emitMessage(tr("已收起桌面悬浮球", "Floating recorder hidden"))
            return
        }
        VoiceRecorderService.setPreferInternalCapture(this, preferInternal)
        requestMicAndRun(PendingPermissionTarget.FLOATING_BALL)
    }

    private fun ensureOverlayAndShowFloatingBall() {
        if (!Settings.canDrawOverlays(this)) {
            emitMessage(tr("请开启「显示在其他应用的上层」以使用桌面悬浮球", "Enable “Display over other apps” to use the floating recorder"))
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
        emitMessage(tr("桌面悬浮球已开启，切去任意 App 随时点红点录声", "Floating recorder on. Switch to any app and tap the red dot to record."))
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
        val displayName = resolveDisplayName(uri) ?: tr("未命名小说.txt", "Untitled book.txt")
        val ext = displayName.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty() && ext !in setOf("txt", "epub")) {
            emitMessage(tr("目前专注支持 TXT 与 EPUB 电子书（暂不解析 .$ext）", "Only TXT and EPUB books are supported (.$ext files can't be read yet)"))
            return
        }
        lifecycleScope.launch {
            isImportingBookState.value = true
            importBookStatusState.value = tr("正在流式建章并自动扫描《${displayName.substringBeforeLast('.')}》主要人物…", "Indexing chapters and scanning characters in “${displayName.substringBeforeLast('.')}”…")
            try {
                val book = appInstance.repository.importBookFromUri(uri, displayName)
                emitMessage(tr("已导入《${book.title}》（共 ${book.totalChapters} 章），角色已就绪", "Imported “${book.title}” (${book.totalChapters} chapters). Cast is ready."))
            } catch (t: Throwable) {
                emitMessage(tr("导入失败：${t.message ?: t.javaClass.simpleName}", "Import failed: ${t.message ?: t.javaClass.simpleName}"))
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
                    } ?: error(tr("无法读取该音视频文件", "Can't read that audio/video file"))
                    dst
                }
                launchPurifySubprocess(tempFile, "IMPORT")
            } catch (t: Throwable) {
                isPurifyingState.value = false
                emitMessage(tr("音视频导入失败：${t.message}", "Audio/video import failed: ${t.message}"))
            }
        }
    }

    private fun handleImportCustomVitsZipUri(uri: Uri) {
        lifecycleScope.launch {
            emitMessage(tr("正在导入并校验专属定制模型包…", "Importing and verifying the custom model pack…"))
            val result = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.use { input ->
                    appInstance.modelManager.importCustomVitsZip(input)
                } ?: Result.failure(IllegalStateException(tr("无法读取所选压缩包文件", "Can't read the selected zip file")))
            }
            if (result.isSuccess) {
                appInstance.playbackController.releaseTtsMemoryNow()
                emitMessage(tr("专属定制离线引擎导入成功，已自动启用", "Custom engine imported and enabled"))
            } else {
                emitMessage(tr("模型包导入失败：${result.exceptionOrNull()?.message ?: "未知错误"}", "Model pack import failed: ${result.exceptionOrNull()?.message ?: "unknown error"}"))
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
                    emitMessage(tr("声线提取完成（${elapsedMs}ms），请试听并命名保存", "Voice extracted (${elapsedMs} ms). Preview it, then name and save."))
                    VoiceRecorderService.consumeCapturedResult(tr("提取完成，请在下方试听并保存", "Done. Preview and save below."))
                } else {
                    outDir.deleteRecursively()
                    val err = resultData?.getString(PurifySubprocessService.KEY_ERROR_MSG) ?: tr("声线净化异常", "Voice cleanup failed")
                    emitMessage(tr("净化失败：$err", "Cleanup failed: $err"))
                    VoiceRecorderService.consumeCapturedResult(tr("轻点按钮开始采集声线", "Tap the button to capture a voice"))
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
            VoiceRecorderService.consumeCapturedResult(tr("请回到声阅界面后重试", "Return to VoiceRead and try again"))
            emitMessage(tr("启动净化进程失败：${t.message}", "Couldn't start cleanup: ${t.message}"))
        }
    }

    private fun togglePreviewAudio(path: String) {
        if (path.isBlank() || !File(path).isFile) {
            emitMessage(tr("音频文件不存在", "Audio file not found"))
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
            emitMessage(tr("无法试听该音频：${it.message}", "Can't preview this audio: ${it.message}"))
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
        val snackbarHostState = remember { SnackbarHostState() }

        val activeTab by activeTabState.collectAsState()
        val subRoute by subRouteState.collectAsState()
        val themeMode by themeModeState.collectAsState()

        val books by appInstance.repository.booksFlow.collectAsState(initial = emptyList())
        val voices by appInstance.repository.voicesFlow.collectAsState(initial = emptyList())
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

        BackHandler(enabled = subRoute != SubRoute.None || activeTab != MainTab.BOOKSHELF) {
            when (val r = subRoute) {
                is SubRoute.CastMapping -> {
                    subRouteState.value = if (r.returnToReader) SubRoute.Reader(r.bookId) else SubRoute.None
                }
                is SubRoute.Reader -> {
                    subRouteState.value = SubRoute.None
                }
                SubRoute.None -> {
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
                                    emitMessage(tr("已从书架移除《${book.title}》", "Removed “${book.title}” from your library"))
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
                                        emitMessage(tr("已保存「$name」并自动绑定给「${bind.characterName}」", "Saved “$name” and assigned it to “${bind.characterName}”"))
                                    } else {
                                        val modeTag = if (useFullbandRaw) tr("24kHz 原声", "24 kHz original") else tr("降噪干声", "Denoised")
                                        emitMessage(tr("声线「$name」（$modeTag）已永久存入本地声线库", "Voice “$name” ($modeTag) saved to your library"))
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
                                    emitMessage(tr("已更新声线「$name」", "Updated voice “$name”"))
                                }
                            },
                            onDeleteVoice = { voice ->
                                scope.launch {
                                    if (playingPreviewPathState.value == voice.cleanWavPath) stopPreviewAudio()
                                    appInstance.repository.deleteVoiceProfile(voice)
                                    emitMessage(tr("已删除声线「${voice.customName}」", "Deleted voice “${voice.customName}”"))
                                }
                            },
                            onToggleMirror = { appInstance.modelManager.setUseMirror(it) },
                            onSelectTtsEngine = { packId ->
                                appInstance.modelManager.selectActiveTtsEngine(packId)
                                appInstance.playbackController.releaseTtsMemoryNow()
                                val label = com.voiceread.app.service.ModelDownloadManager.displayNameForEngine(packId)
                                emitMessage(tr("已切换至 $label，下次点击朗读即刻生效", "Switched to $label. Applies the next time you press play."))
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
                                appInstance.modelManager.deletePack(packId)
                                emitMessage(tr("已清理本地模型文件", "Model files deleted"))
                            },
                            onReleaseTtsMemory = {
                                appInstance.playbackController.releaseTtsMemoryNow()
                                emitMessage(tr("已销毁 :tts 推理子进程，内存已归还系统", "Speech engine stopped and its memory released"))
                            },
                            onClearAudioCache = {
                                scope.launch(Dispatchers.IO) {
                                    appInstance.audioCache.clearAllCache()
                                }
                                emitMessage(tr("已清空本地章节音频缓存", "Chapter audio cache cleared"))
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

                    is SubRoute.Reader -> {
                        ReaderRouteHost(
                            bookId = route.bookId,
                            voices = voices,
                            playbackState = playbackState,
                            modelPacks = modelPacks,
                            activeTtsEngineId = activeTtsEngineId,
                            themeMode = themeMode,
                            onBack = { subRouteState.value = SubRoute.None },
                            onOpenCast = { subRouteState.value = SubRoute.CastMapping(route.bookId, returnToReader = true) },
                            onSelectTtsEngine = { packId ->
                                appInstance.modelManager.selectActiveTtsEngine(packId)
                                appInstance.playbackController.releaseTtsMemoryNow()
                                val label = com.voiceread.app.service.ModelDownloadManager.displayNameForEngine(packId)
                                emitMessage(tr("已切换至 $label", "Switched to $label"))
                            },
                            onChangeTheme = { themeModeState.value = it },
                            onChangeLang = { appInstance.playbackController.setLanguageOverride(it) },
                            onChangeSpeed = { spd ->
                                appInstance.playbackController.setPlaybackSpeed(spd)
                                emitMessage(tr("朗读语速已切换为 ${spd}x", "Reading speed set to ${spd}x"))
                            },
                            onChangeDspPreset = { presetId ->
                                appInstance.playbackController.setDspPreset(presetId)
                                val label = com.voiceread.tts.DspPreset.fromId(presetId).displayName
                                emitMessage(tr("听感风格已切换为「$label」", "Sound profile set to “$label”"))
                            },
                            onChangeCustomVoiceMode = { mode ->
                                appInstance.playbackController.setCustomVoiceMode(mode)
                                val label = when (mode) {
                                    0 -> tr("清润女声 · 离线原声", "Clear female voice · built-in")
                                    1 -> tr("温婉女声 · 离线原声", "Gentle female voice · built-in")
                                    else -> tr("按剧本角色分配", "Per-character casting")
                                }
                                emitMessage(tr("已切换音色模式：$label", "Voice mode: $label"))
                            }
                        )
                    }

                    is SubRoute.CastMapping -> {
                        CastMappingRouteHost(
                            bookId = route.bookId,
                            returnToReader = route.returnToReader,
                            voices = voices,
                            playingPreviewPath = playingPreviewPath,
                            isDirectorReady = modelPacks.firstOrNull { it.id == "director_qwen3_06b" }?.isDownloaded == true,
                            onBack = {
                                stopPreviewAudio()
                                subRouteState.value = if (route.returnToReader) {
                                    SubRoute.Reader(route.bookId)
                                } else SubRoute.None
                            },
                            onOpenModelHubForDirector = {
                                stopPreviewAudio()
                                subRouteState.value = SubRoute.None
                                activeTabState.value = MainTab.MODELS
                                emitMessage(tr("可在下方按需下载「本地 AI 剧本导演」模型包", "You can download the “Local AI director” pack below"))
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
                            onStartReading = {
                                stopPreviewAudio()
                                subRouteState.value = SubRoute.Reader(route.bookId)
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
                                    text = tr("录完保存后将自动绑定给角色「${pb.characterName}」", "After you save, this voice will be assigned to “${pb.characterName}”"),
                                    color = colors.accent,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = onDismissPendingBind, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Rounded.Close, tr("取消自动绑定", "Cancel auto-assign"), tint = colors.accent, modifier = Modifier.size(16.dp))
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
                            builtInVoices = if (appInstance.modelManager.isBertCustomVitsReady()) {
                                com.voiceread.app.service.TtsPlaybackController.builtInBertVoices()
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
                            onTogglePreviewAudio = onTogglePreview,
                            onSaveDraftVoice = onSaveDraft,
                            onDiscardDraft = onDiscardDraft,
                            onEditVoiceMeta = onEditVoiceMeta,
                            onDeleteVoice = onDeleteVoice
                        )
                        MainTab.MODELS -> ModelHubScreen(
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
        val characters by charsFlow.collectAsState(initial = emptyList())
        val audioCacheRevision by appInstance.audioCache.revision.collectAsState()

        var chapters by remember(bookId) { mutableStateOf<List<BookChapterEntity>>(emptyList()) }
        var currentChapterIdx by remember(bookId) { mutableIntStateOf(-1) }
        var scriptLines by remember(bookId) { mutableStateOf<List<ScriptLine>>(emptyList()) }
        var scriptReloadToken by remember { mutableIntStateOf(0) }
        var chapterCachedCount by remember(bookId) { mutableIntStateOf(0) }

        val downloadedEngines = remember(modelPacks) {
            modelPacks
                .filter { it.category == com.voiceread.app.service.ModelPackCategory.TTS_CORE && it.isDownloaded }
                .map { it.id to com.voiceread.app.service.ModelDownloadManager.shortLabelForEngine(it.id) }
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

        LaunchedEffect(book?.id, book?.castTopX, activeChapterIdx, scriptReloadToken, characters.size) {
            val b = book ?: return@LaunchedEffect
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
                val lines = if (chIdx == activeChapterIdx && scriptLines.isNotEmpty()) {
                    scriptLines
                } else {
                    appInstance.repository.loadChapterScript(targetBook, chIdx)
                }
                val chTitle = chapters.getOrNull(chIdx)?.title ?: tr("第 ${chIdx + 1} 章", "Chapter ${chIdx + 1}")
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

        ReaderScreen(
            book = currentBook,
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
                    val resumeFrom = playbackState.currentLineOrder.takeIf { it >= 0 } ?: 0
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
                    scriptReloadToken++
                    emitMessage(tr("已更新该句台词说话人", "Speaker updated for this line"))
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
        returnToReader: Boolean,
        voices: List<VoiceProfileEntity>,
        playingPreviewPath: String?,
        isDirectorReady: Boolean,
        onBack: () -> Unit,
        onOpenModelHubForDirector: () -> Unit,
        onTogglePreview: (String) -> Unit,
        onGoRecordNewVoice: (characterId: String, characterName: String) -> Unit,
        onStartReading: () -> Unit
    ) {
        val scope = rememberCoroutineScope()
        val bookFlow = remember(bookId) { appInstance.repository.observeBook(bookId) }
        val charsFlow = remember(bookId) { appInstance.repository.observeCharacters(bookId) }

        val book by bookFlow.collectAsState(initial = null)
        val characters by charsFlow.collectAsState(initial = emptyList())
        val currentBook = book ?: return
        val effectiveVoices = remember(voices) {
            if (appInstance.modelManager.isBertCustomVitsReady()) {
                val builtIns = com.voiceread.app.service.TtsPlaybackController.builtInBertVoices()
                val existingIds = voices.map { it.id }.toSet()
                builtIns.filter { it.id !in existingIds } + voices
            } else {
                voices
            }
        }

        CastMappingScreen(
            book = currentBook,
            characters = characters,
            voices = effectiveVoices,
            isDirectorModelReady = isDirectorReady,
            playingPreviewPath = playingPreviewPath,
            onBack = onBack,
            onTopXChanged = { topX ->
                scope.launch { appInstance.repository.updateBookTopX(currentBook.id, topX) }
            },
            onModeChanged = { mode ->
                scope.launch {
                    appInstance.repository.updateCastMode(currentBook.id, mode)
                    emitMessage(
                        if (mode == "FAST_ZERO_MODEL") tr("已切换为「极速零模型」角色拆解引擎", "Switched to the fast rule-based cast engine")
                        else tr("已启用「本地 AI 剧本导演」群戏精修模式", "Local AI director enabled for group scenes")
                    )
                }
            },
            onOpenModelHubForDirector = onOpenModelHubForDirector,
            onAutoAssignClick = {
                scope.launch {
                    if (effectiveVoices.isEmpty()) {
                        emitMessage(tr("本地声线库为空，请先去「声线」页录一条声线", "No voices yet. Record one on the Voices tab first."))
                    } else {
                        appInstance.repository.autoAssignCastVoices(currentBook.id, currentBook.castTopX)
                        emitMessage(tr("已包含预置精调原声并自动分配 Top-${currentBook.castTopX} 角色声线", "Built-in voices included; voices auto-assigned to the top ${currentBook.castTopX} roles"))
                    }
                }
            },
            onAssignVoice = { charId, voiceId ->
                scope.launch { appInstance.repository.assignVoiceToCharacter(currentBook.id, charId, voiceId) }
            },
            onToggleCharacterGender = { charId, currentGender ->
                scope.launch { appInstance.repository.toggleCharacterGender(currentBook.id, charId, currentGender) }
            },
            onTogglePreviewVoice = onTogglePreview,
            onGoRecordNewVoice = { charId ->
                val charName = characters.firstOrNull { it.characterId == charId }?.canonicalName ?: tr("角色", "Character")
                onGoRecordNewVoice(charId, charName)
            },
            onStartMultiVoiceReading = onStartReading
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
                                contentDescription = tab.label,
                                tint = if (selected) colors.accent else colors.textSecondary,
                                modifier = Modifier.size(19.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = tab.label,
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
