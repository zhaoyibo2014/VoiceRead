package com.voiceread.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.service.RecorderUiState
import com.voiceread.app.ui.components.FluidWaveformBars
import com.voiceread.app.ui.theme.LocalVoiceReadColors
import com.voiceread.book.tr
import kotlinx.coroutines.launch
import kotlin.math.abs

data class PendingPurifiedDraft(
    val voiceId: String,
    val dirPath: String,
    val cleanWavPath: String,
    val rawWavPath: String,
    val refText: String,
    val detectedGender: String,
    val f0MedianHz: Float,
    val durationSec: Float,
    val sourceType: String
)

@Composable
fun VoiceStudioScreen(
    voices: List<VoiceProfileEntity>,
    builtInVoices: List<VoiceProfileEntity> = emptyList(),
    recorderState: RecorderUiState,
    isFloatingBallActive: Boolean,
    defaultFullbandRaw: Boolean,
    isPurifying: Boolean,
    pendingDraft: PendingPurifiedDraft?,
    playingPreviewPath: String?,
    onStartInternalRecord: () -> Unit,
    onStartMicRecord: () -> Unit,
    onToggleFloatingBall: (preferInternal: Boolean) -> Unit,
    onStopRecord: () -> Unit,
    onImportAudioFile: () -> Unit,
    onTogglePreviewAudio: (String) -> Unit,
    onSaveDraftVoice: (PendingPurifiedDraft, String, String, String, Boolean) -> Unit,
    onDiscardDraft: () -> Unit,
    onEditVoiceMeta: (String, String, String, String) -> Unit,
    onDeleteVoice: (VoiceProfileEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // 0 = 手机内录, 1 = 麦克风, 2 = 导入文件（顶部三按钮 + 下方采集卡片全区域支持探探式左右划动翻页）
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })
    var editingVoice by remember { mutableStateOf<VoiceProfileEntity?>(null) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(horizontal = 20.dp),
        contentPadding = PaddingValues(top = 16.dp, bottom = 114.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text(
                    text = tr("声线工坊", "Voice Studio"),
                    color = colors.textPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.6).sp
                )
                Text(
                    text = tr("一次采集、自定义命名并永久本地复用", "Capture once, name it, reuse it locally forever"),
                    color = colors.textSecondary,
                    fontSize = 12.5.sp
                )
            }
        }

        // 顶部三态切换胶囊（同时支持点击 + 区域内左右划动翻页）
        item {
            var barDragAccum by remember { mutableStateOf(0f) }
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = colors.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(pagerState) {
                        detectHorizontalDragGestures(
                            onDragStart = { barDragAccum = 0f },
                            onHorizontalDrag = { _, dragAmount -> barDragAccum += dragAmount },
                            onDragEnd = {
                                val threshold = 48f
                                val target = when {
                                    barDragAccum < -threshold -> (pagerState.currentPage + 1).coerceAtMost(2)
                                    barDragAccum > threshold -> (pagerState.currentPage - 1).coerceAtLeast(0)
                                    else -> pagerState.currentPage
                                }
                                if (target != pagerState.currentPage) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    scope.launch { pagerState.animateScrollToPage(target) }
                                }
                                barDragAccum = 0f
                            }
                        )
                    }
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val modes = listOf(tr("手机内录", "Internal audio"), tr("麦克风", "Microphone"), tr("导入文件", "Import file"))
                    modes.forEachIndexed { idx, label ->
                        val active = pagerState.currentPage == idx
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.surface else Color.Transparent,
                            shadowElevation = if (active) 2.dp else 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(vertical = 9.dp)
                            ) {
                                Text(
                                    text = label,
                                    color = if (active) colors.textPrimary else colors.textSecondary,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }
            }
        }

        // 探探式跟手左右划动翻页采集卡片（带轻盈倾角、景深缩放与渐变过渡）
        item {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                HorizontalPager(
                    state = pagerState,
                    pageSpacing = 12.dp,
                    modifier = Modifier.fillMaxWidth()
                ) { page ->
                    val pageOffset = (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
                    val absOffset = abs(pageOffset).coerceIn(0f, 1f)

                    CaptureModeCard(
                        page = page,
                        recorderState = recorderState,
                        isFloatingBallActive = isFloatingBallActive,
                        isPurifying = isPurifying,
                        onStartInternal = onStartInternalRecord,
                        onStartMic = onStartMicRecord,
                        onStopRecord = onStopRecord,
                        onImportAudio = onImportAudioFile,
                        onToggleFloatingBall = { onToggleFloatingBall(page == 0) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                val scale = 1f - 0.055f * absOffset
                                scaleX = scale
                                scaleY = scale
                                rotationZ = -pageOffset * 3.8f
                                alpha = 1f - 0.32f * absOffset
                            }
                    )
                }

                Spacer(Modifier.height(10.dp))
                // 底部三点翻页指示器
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    repeat(3) { idx ->
                        val active = pagerState.currentPage == idx
                        Box(
                            modifier = Modifier
                                .height(5.dp)
                                .width(if (active) 18.dp else 6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (active) colors.accent else colors.hairline)
                        )
                    }
                }
            }
        }

        // 刻录完成后弹出：AB 试听 + 24kHz 原声/降噪选择 + 自定义命名与性别确认
        item {
            AnimatedVisibility(visible = pendingDraft != null) {
                pendingDraft?.let { draft ->
                    DraftSaveCard(
                        draft = draft,
                        defaultFullbandRaw = defaultFullbandRaw,
                        playingPreviewPath = playingPreviewPath,
                        onTogglePreview = onTogglePreviewAudio,
                        onSave = { name, gender, refText, useFullband ->
                            onSaveDraftVoice(draft, name, gender, refText, useFullband)
                        },
                        onDiscard = onDiscardDraft
                    )
                }
            }
        }

        // 1. 预置离线精调原声（真 BERT 双女声，独立分区展示）
        if (builtInVoices.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = tr("预置离线精调原声 (${builtInVoices.size})", "Built-in voices (${builtInVoices.size})"),
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = tr("真 BERT 韵律 · 0ms 瞬切", "True-BERT prosody · instant switch"),
                        color = colors.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            items(builtInVoices, key = { "builtin_${it.id}" }) { voice ->
                BuiltInVoiceItemCard(voice = voice)
            }
        }

        // 2. 本地录制声线 vs 3. 本地上传/导入声线（分区清晰隔离）
        val recordedVoices = voices.filter { !it.isBuiltIn && it.sourceType != "IMPORT" && it.sourceType != "BUILTIN" }
        val importedVoices = voices.filter { !it.isBuiltIn && it.sourceType == "IMPORT" }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = tr("本地录制声线 (${recordedVoices.size})", "Recorded voices (${recordedVoices.size})"),
                    color = colors.textPrimary,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = tr("手机内录 / 麦克风", "Internal audio / mic"),
                    color = colors.textSecondary,
                    fontSize = 12.sp
                )
            }
        }

        if (recordedVoices.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = tr("暂无本地录制声线。使用上方「手机内录」或「麦克风」即可录制。", "No recorded voices yet. Use “Internal audio” or “Microphone” above."),
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(recordedVoices, key = { it.id }) { voice ->
                VoiceLibraryItemCard(
                    voice = voice,
                    isPlaying = playingPreviewPath == voice.cleanWavPath,
                    onPlayToggle = { onTogglePreviewAudio(voice.cleanWavPath) },
                    onEdit = { editingVoice = voice },
                    onDelete = { onDeleteVoice(voice) }
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = tr("本地上传 / 导入声线 (${importedVoices.size})", "Imported voices (${importedVoices.size})"),
                    color = colors.textPrimary,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = tr("音视频文件提取", "From audio/video files"),
                    color = colors.textSecondary,
                    fontSize = 12.sp
                )
            }
        }

        if (importedVoices.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface,
                    border = BorderStroke(0.75.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = tr("暂无本地导入声线。划动上方卡片到「导入本地音视频」即可上传提取。", "No imported voices yet. Swipe the cards above to “Import audio/video”."),
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(importedVoices, key = { it.id }) { voice ->
                VoiceLibraryItemCard(
                    voice = voice,
                    isPlaying = playingPreviewPath == voice.cleanWavPath,
                    onPlayToggle = { onTogglePreviewAudio(voice.cleanWavPath) },
                    onEdit = { editingVoice = voice },
                    onDelete = { onDeleteVoice(voice) }
                )
            }
        }
    }

    editingVoice?.let { target ->
        EditVoiceDialog(
            voice = target,
            onDismiss = { editingVoice = null },
            onConfirm = { newName, newGender, newRefText ->
                onEditVoiceMeta(target.id, newName, newGender, newRefText)
                editingVoice = null
            }
        )
    }
}

@Composable
private fun CaptureModeCard(
    page: Int,
    recorderState: RecorderUiState,
    isFloatingBallActive: Boolean,
    isPurifying: Boolean,
    onStartInternal: () -> Unit,
    onStartMic: () -> Unit,
    onStopRecord: () -> Unit,
    onImportAudio: () -> Unit,
    onToggleFloatingBall: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalVoiceReadColors.current
    val haptics = LocalHapticFeedback.current

    val title = when (page) {
        0 -> tr("手机内录 · 零环境杂音", "Internal audio · no room noise")
        1 -> tr("麦克风直录 · 原声采集", "Microphone · record live")
        else -> tr("导入本地音视频", "Import audio/video")
    }
    val hint = when (page) {
        0 -> tr("直接捕获手机内部播放的纯净媒体音轨（10~15 秒），无环境杂音，录完立即自动释放通道", "Captures 10–15 seconds of the audio playing on this phone, with no room noise. The capture channel is released as soon as it finishes.")
        1 -> tr("适合安静环境下录自己或身边人的原声（10~15 秒），保留完整 24kHz 高频泛音", "For recording yourself or someone nearby in a quiet room (10–15 seconds), keeping the full 24 kHz detail.")
        else -> tr("从手机相册或文件夹选择任意短视频、录音文件，本地自动优选 8~14 秒清晰独白", "Pick a video or recording from your phone. The clearest 8–14 seconds of speech are selected automatically.")
    }
    val btnColor by animateColorAsState(
        targetValue = when {
            recorderState.isRecording -> Color(0xFFEF4444)
            page == 0 -> colors.accent
            page == 1 -> Color(0xFFE11D48)
            else -> colors.accent
        },
        label = "captureBtn"
    )

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = colors.surface,
        border = BorderStroke(0.8.dp, colors.hairline),
        shadowElevation = 3.dp,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = hint,
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 18.sp
            )
            Spacer(Modifier.height(16.dp))

            FluidWaveformBars(
                level = recorderState.liveLevel,
                isActive = recorderState.isRecording,
                barColor = if (recorderState.isRecording) Color(0xFFEF4444) else colors.accent,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            )

            Spacer(Modifier.height(14.dp))

            if (isPurifying) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 12.dp)
                ) {
                    CircularProgressIndicator(
                        color = colors.accent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = tr("正在本地净化人声并自动识别男女声…", "Cleaning the recording and detecting the voice type…"),
                        color = colors.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .clip(CircleShape)
                        .background(btnColor.copy(alpha = 0.14f))
                        .padding(7.dp)
                        .clip(CircleShape)
                        .background(btnColor)
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            when {
                                recorderState.isRecording -> onStopRecord()
                                page == 0 -> onStartInternal()
                                page == 1 -> onStartMic()
                                else -> onImportAudio()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            recorderState.isRecording -> Icons.Rounded.Stop
                            page == 0 -> Icons.Rounded.Hearing
                            page == 1 -> Icons.Rounded.Mic
                            else -> Icons.Rounded.AudioFile
                        },
                        contentDescription = title,
                        tint = Color.White,
                        modifier = Modifier.size(30.dp)
                    )
                }

                Spacer(Modifier.height(10.dp))
                val statusLine = when {
                    recorderState.isRecording -> {
                        val secStr = String.format("%.1fs / %.0fs", recorderState.elapsedSec, recorderState.maxSec)
                        val sig = if (recorderState.isSignalDetected) tr("🔊 收到清晰人声", "🔊 Hearing clear speech") else tr("🔇 等待声音…", "🔇 Waiting for sound…")
                        "$secStr  ·  $sig"
                    }
                    page == 2 -> tr("点击上方按钮从相册或文件夹选择音视频", "Tap the button above to choose an audio or video file")
                    else -> recorderState.statusText
                }
                Text(
                    text = statusLine,
                    color = if (recorderState.lastCaptureSilentWarning) Color(0xFFD97706) else colors.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = if (recorderState.isRecording) FontWeight.SemiBold else FontWeight.Normal
                )

                if (page == 0 || page == 1) {
                    Spacer(Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (isFloatingBallActive) colors.accentSoft else colors.surfaceElevated,
                        border = BorderStroke(
                            1.dp,
                            if (isFloatingBallActive) colors.accent else colors.hairline
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleFloatingBall()
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.PictureInPictureAlt,
                                contentDescription = null,
                                tint = if (isFloatingBallActive) colors.accent else colors.textPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (isFloatingBallActive) tr("桌面悬浮球已开启（点击收起）", "Floating recorder on (tap to hide)") else tr("开启桌面悬浮球（随时一键采录）", "Turn on floating recorder"),
                                color = if (isFloatingBallActive) colors.accent else colors.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftSaveCard(
    draft: PendingPurifiedDraft,
    defaultFullbandRaw: Boolean,
    playingPreviewPath: String?,
    onTogglePreview: (String) -> Unit,
    onSave: (String, String, String, Boolean) -> Unit,
    onDiscard: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var customName by remember(draft.voiceId) {
        val gLabel = when (draft.detectedGender) {
            "FEMALE" -> tr("女声", "Female")
            "MALE" -> tr("男声", "Male")
            else -> tr("声线", "Custom")
        }
        mutableStateOf(tr("我的$gLabel #${(draft.voiceId.hashCode() and 0xFF) % 99 + 1}", "$gLabel voice #${(draft.voiceId.hashCode() and 0xFF) % 99 + 1}"))
    }
    var selectedGender by remember(draft.voiceId) { mutableStateOf(draft.detectedGender) }
    var refText by remember(draft.voiceId) { mutableStateOf(draft.refText) }
    var useFullbandRaw by remember(draft.voiceId) { mutableStateOf(defaultFullbandRaw) }

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = colors.surface,
        border = BorderStroke(1.2.dp, colors.accent.copy(alpha = 0.55f)),
        shadowElevation = 4.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.GraphicEq, null, tint = colors.accent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = tr("声线已提取就绪 · 试听并命名保存", "Voice ready · preview, name and save"),
                    color = colors.accent,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(12.dp))

            // AB 试听对比按钮
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                val playingClean = playingPreviewPath == draft.cleanWavPath
                val playingRaw = playingPreviewPath == draft.rawWavPath
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (playingClean) colors.accent else colors.accentSoft,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onTogglePreview(draft.cleanWavPath) }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (playingClean) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            null,
                            tint = if (playingClean) Color.White else colors.accent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = tr("试听降噪干声 (${String.format("%.1fs", draft.durationSec)})", "Preview denoised (${String.format("%.1fs", draft.durationSec)})"),
                            color = if (playingClean) Color.White else colors.accent,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (playingRaw) colors.textPrimary else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(0.85f)
                        .clickable { onTogglePreview(draft.rawWavPath) }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (playingRaw) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            null,
                            tint = if (playingRaw) Color.White else colors.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(3.dp))
                        Text(
                            text = tr("24kHz 原声试听", "Preview 24 kHz original"),
                            color = if (playingRaw) Color.White else colors.textSecondary,
                            fontSize = 12.5.sp
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                text = tr("选择用于克隆的音轨（无配乐时选 24kHz 原声保留高频泛音，还原度更高）", "Choose the track to clone from (with no background music, the 24 kHz original keeps more detail)"),
                color = colors.textSecondary,
                fontSize = 11.5.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (useFullbandRaw) colors.accent else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { useFullbandRaw = true }
                ) {
                    Text(
                        text = tr("✨ 24kHz 原声直出", "✨ 24 kHz original"),
                        color = if (useFullbandRaw) Color.White else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (!useFullbandRaw) colors.accent else colors.surfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { useFullbandRaw = false }
                ) {
                    Text(
                        text = tr("🔇 降噪去杂音干声", "🔇 Denoised"),
                        color = if (!useFullbandRaw) Color.White else colors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = customName,
                onValueChange = { customName = it },
                label = { Text(tr("自定义声线名称（方便连接小说角色）", "Voice name (helps match it to characters)")) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(10.dp))
            Text(
                text = tr("音高检测：${if (draft.f0MedianHz > 0) "${draft.f0MedianHz.toInt()} Hz · " else ""}确认声线性别（自动匹配男女主角）", "Pitch: ${if (draft.f0MedianHz > 0) "${draft.f0MedianHz.toInt()} Hz · " else ""}confirm the voice type (used for auto-casting)"),
                color = colors.textSecondary,
                fontSize = 11.5.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("FEMALE" to tr("♀ 女声", "♀ Female"), "MALE" to tr("♂ 男声", "♂ Male"), "NEUTRAL" to tr("◎ 中性/旁白", "◎ Neutral / narrator")).forEach { (code, label) ->
                    val chosen = selectedGender == code
                    val badgeColor = when (code) {
                        "FEMALE" -> colors.femaleBadge
                        "MALE" -> colors.maleBadge
                        else -> colors.accent
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (chosen) badgeColor else colors.surfaceElevated,
                        modifier = Modifier.clickable { selectedGender = code }
                    ) {
                        Text(
                            text = label,
                            color = if (chosen) Color.White else colors.textSecondary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = refText,
                onValueChange = { refText = it },
                label = { Text(tr("参考原话字幕（可选，填准可进一步提升克隆神韵）", "Transcript of the clip (optional; an accurate one improves the clone)")) },
                maxLines = 2,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDiscard) {
                    Text(tr("放弃", "Discard"), color = colors.textSecondary)
                }
                Spacer(Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = colors.accent,
                    modifier = Modifier.clickable {
                        onSave(customName.trim().ifEmpty { tr("自定义声线", "Custom voice") }, selectedGender, refText.trim(), useFullbandRaw)
                    }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(tr("永久保存到声线库", "Save to voice library"), color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun BuiltInVoiceItemCard(voice: VoiceProfileEntity) {
    val colors = LocalVoiceReadColors.current
    val sidLabel = if (voice.id.endsWith("sid1")) "SID 1" else "SID 0"
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.accentSoft.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.accent.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = voice.customName.take(1),
                    color = colors.accent,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = voice.customName,
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.accent.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = tr("预置精调 · $sidLabel", "Built-in · $sidLabel"),
                            color = colors.accent,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(
                    text = tr("♀ 女声 · 44.1kHz 原生直出 · 剧本拆声自动可用", "♀ Female · native 44.1 kHz · available for auto-casting"),
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
            }
        }
    }
}

@Composable
private fun VoiceLibraryItemCard(
    voice: VoiceProfileEntity,
    isPlaying: Boolean,
    onPlayToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalVoiceReadColors.current
    val badgeColor = when (voice.gender) {
        "FEMALE" -> colors.femaleBadge
        "MALE" -> colors.maleBadge
        else -> colors.accent
    }
    val genderText = when (voice.gender) {
        "FEMALE" -> tr("♀ 女声", "♀ Female")
        "MALE" -> tr("♂ 男声", "♂ Male")
        else -> tr("◎ 旁白/中性", "◎ Narrator / neutral")
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(badgeColor.copy(alpha = 0.14f))
                    .clickable(onClick = onPlayToggle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = tr("试听", "Preview"),
                    tint = badgeColor,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = voice.customName,
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = badgeColor.copy(alpha = 0.12f)
                    ) {
                        Text(
                            text = genderText,
                            color = badgeColor,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Spacer(Modifier.height(3.dp))
                val latentsReady = voice.spkEmbPath.isNotBlank()
                Text(
                    text = tr("${String.format("%.1fs", voice.durationSec)} · ${if (latentsReady) "声纹特征已就绪" else "首次朗读自动提取特征"}", "${String.format("%.1fs", voice.durationSec)} · ${if (latentsReady) "voiceprint ready" else "voiceprint is built on first use"}"),
                    color = colors.textSecondary,
                    fontSize = 11.5.sp
                )
            }
            IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Edit, tr("重命名", "Rename"), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.DeleteOutline, tr("删除", "Delete"), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun EditVoiceDialog(
    voice: VoiceProfileEntity,
    onDismiss: () -> Unit,
    onConfirm: (String, String, String) -> Unit
) {
    val colors = LocalVoiceReadColors.current
    var name by remember { mutableStateOf(voice.customName) }
    var gender by remember { mutableStateOf(voice.gender) }
    var refText by remember { mutableStateOf(voice.refText) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("编辑声线信息", "Edit voice")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(tr("声线名称", "Voice name")) },
                    singleLine = true
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("FEMALE" to tr("♀ 女声", "♀ Female"), "MALE" to tr("♂ 男声", "♂ Male"), "NEUTRAL" to tr("◎ 中性", "◎ Neutral")).forEach { (code, label) ->
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (gender == code) colors.accent else colors.surfaceElevated,
                            modifier = Modifier.clickable { gender = code }
                        ) {
                            Text(
                                text = label,
                                color = if (gender == code) Color.White else colors.textPrimary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = refText,
                    onValueChange = { refText = it },
                    label = { Text(tr("参考原话文本", "Clip transcript")) },
                    maxLines = 2
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name.trim().ifEmpty { voice.customName }, gender, refText.trim()) }) {
                Text(tr("保存", "Save"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) }
        }
    )
}
